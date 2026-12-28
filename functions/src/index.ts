import { createHash, randomBytes, randomUUID } from "node:crypto";
import { initializeApp } from "firebase-admin/app";
import { getFirestore, FieldValue } from "firebase-admin/firestore";
import { HttpsError, onCall } from "firebase-functions/v2/https";
export { familySync } from "./sync";

initializeApp();
const db = getFirestore();
const limit = 10;
const fields = {
  get: [],
  create: ["epoch"],
  rename: ["membershipId", "revision", "name"],
  profile: ["membershipId", "revision", "name"],
  remove: ["membershipId", "revision", "target"],
  transfer: ["membershipId", "revision", "target"],
  delete: ["membershipId", "revision"],
  leave: ["membershipId", "revision"],
  invite: ["membershipId", "revision"],
  revoke: ["membershipId", "revision", "target", "inviteId"],
  preview: ["token"],
  accept: ["token", "epoch", "name", "inviter", "memberCount"],
};

function invalid(): never {
  throw new HttpsError("invalid-argument", "Invalid family request");
}

function denied(): never {
  throw new HttpsError("permission-denied", "Membership or role required");
}

function stale(): never {
  throw new HttpsError("failed-precondition", "Refresh family state");
}

function validName(value: unknown): value is string {
  return typeof value === "string" && value.trim().length > 0 && value.length <= 60 &&
    !/[\p{Cc}\p{Cs}\u2028\u2029\u202a-\u202e\u2066-\u2069]/u.test(value);
}

function validate(data: unknown) {
  if (!data || typeof data !== "object" || Array.isArray(data)) invalid();
  const input = data as Record<string, unknown>;
  const action = input.action as keyof typeof fields;
  if (typeof action !== "string" || !Object.hasOwn(fields, action)) invalid();
  const required = fields[action];
  if (Object.keys(input).length !== required.length + 1 ||
      !required.every(key => Object.hasOwn(input, key))) invalid();
  for (const key of required) {
    const value = input[key];
    if (key === "token") {
      // Проверяем формат после учёта попытки, включая неудачный подбор.
      continue;
    } else if (key === "inviteId") {
      if (typeof value !== "string" || !/^[a-f0-9]{64}$/.test(value)) invalid();
    } else if (key === "memberCount") {
      if (!Number.isInteger(value) || Number(value) < 1 || Number(value) > limit) invalid();
    } else if (key === "revision") {
      if (!Number.isSafeInteger(value) || Number(value) < 1) invalid();
    } else if (key === "name" || key === "inviter") {
      if (!validName(value)) invalid();
    } else if (key === "epoch" && value === "") {
      continue;
    } else if (typeof value !== "string" || !/^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(value)) {
      invalid();
    }
  }
  return {
    action, revision: input.revision, membershipId: input.membershipId,
    epoch: input.epoch, target: input.target, name: String(input.name ?? "").trim(),
    token: input.token, inviteId: input.inviteId, inviter: input.inviter, memberCount: input.memberCount,
  };
}

interface Member {
  uid: string;
  name: string;
  membershipId: string;
  role: "owner" | "member";
  invitation?: { id: string; expiresAt: number };
}

const invitations = db.collection("invitations");
const lifetime = 24 * 60 * 60 * 1000;

function activeInvite(member: Member, now: number) {
  return member.invitation && member.invitation.expiresAt > now ? member.invitation : undefined;
}

function visibleMembers(members: Member[], viewer: Member, now: number) {
  return members.map(member => {
    const { uid, name, membershipId, role } = member;
    const active = activeInvite(member, now);
    const visible = active && (viewer.role === "owner" || viewer.uid === uid);
    return { uid, name, membershipId, role, ...(visible ? { invitation: active.id } : {}) };
  });
}

export const family = onCall({
  region: "me-west1",
  minInstances: 0,
  maxInstances: 2,
  memory: "256MiB",
  cpu: 1,
  concurrency: 8,
  timeoutSeconds: 20,
  enforceAppCheck: false,
}, async request => {
  const uid = request.auth?.uid;
  if (!uid) throw new HttpsError("unauthenticated", "Sign in required");
  if (uid.includes("/") || uid === "." || uid === "..") denied();
  if (request.rawRequest.rawBody.length > 2048) invalid();
  const input = validate(request.data);
  const userRef = db.collection("users").doc(uid);
  const result = await db.runTransaction(async tx => {
    const user = (await tx.get(userRef)).data() ?? {};
    const epoch = user.epoch ?? "";
    const empty = { epoch, family: null };
    const { action } = input;
    // Обе квоты привязаны к UID и сохраняются при закрытии семьи.
    const now = Date.now();
    const counter = action === "get" || action === "preview" ? "getAttempts" : "attempts";
    const attempts: number[] = (user[counter] ?? []).filter((time: number) => time > now - 60_000);
    if (attempts.length >= (counter === "getAttempts" ? 60 : 12)) {
      throw new HttpsError("resource-exhausted", "Try again later");
    }
    const recordAttempt = () => {
      tx.set(userRef, { [counter]: [...attempts, now] }, { merge: true });
    };

    const joining = action === "preview" || action === "accept";
    if (joining && (typeof input.token !== "string" || !/^[a-f0-9]{64}$/.test(input.token))) {
      recordAttempt();
      return { malformed: true };
    }
    const invitation = joining
      ? await tx.get(invitations.doc(createHash("sha256").update(input.token as string).digest("hex")))
      : undefined;
    const ticket = invitation?.data();
    const replay = ticket?.usedBy === uid;
    if (replay && action === "preview") {
      recordAttempt();
      return { joined: true };
    }
    if (joining && !replay && (user.familyId || !ticket || ticket.usedBy || ticket.expiresAt <= Date.now())) {
      recordAttempt();
      if (user.familyId) return { issue: "alreadyMember" };
      if (!ticket) return { issue: "invalid" };
      return { issue: ticket.usedBy ? "used" : "expired" };
    }

    if (!user.familyId && (!joining || replay)) {
      recordAttempt();
      if (replay) return { ...empty, joined: true };
      if (action === "get") return empty;
      if (action !== "create" || input.epoch !== epoch) return { ...empty, stale: true };
      const ref = db.collection("families").doc();
      const membershipId = randomUUID();
      const display = request.auth?.token.name;
      const owner: Member = {
        uid, membershipId, role: "owner", name: validName(display) ? display.trim() : "Участник",
      };
      const state = { name: "Наша семья", ownerUid: uid, memberCount: 1, revision: 1 };
      tx.create(ref, { ...state, status: "active", protocolVersion: 1, createdAt: FieldValue.serverTimestamp() });
      tx.create(ref.collection("members").doc(uid), owner);
      tx.set(userRef, { familyId: ref.id, membershipId, epoch: randomUUID() }, { merge: true });
      return { family: { id: ref.id, ...state, members: [owner] } };
    }

    const ref = db.collection("families").doc(user.familyId ?? ticket!.familyId);
    const roster = ref.collection("members");
    const [snapshot, rows] = await Promise.all([tx.get(ref), tx.get(roster.limit(limit + 1))]);
    const state = snapshot.data();
    const members = rows.docs.map(doc => doc.data() as Member);
    const me = members.find(member => member.uid === uid);
    if (state?.status !== "active" || state.protocolVersion !== 1 || members.length > limit ||
        members.length !== state.memberCount || members.filter(m => m.role === "owner").length !== 1 ||
        !members.some(m => m.uid === state.ownerUid && m.role === "owner")) denied();

    if (joining && !replay) {
      const creator = members.find(m => m.membershipId === ticket!.membershipId);
      const binding = creator && await tx.get(db.collection("users").doc(creator.uid));
      recordAttempt();
      if (!creator || creator.invitation?.id !== invitation!.id || binding?.get("familyId") !== ref.id ||
          binding.get("membershipId") !== creator.membershipId) return { issue: "invalid" };
      if (ticket!.expiresAt <= Date.now()) return { issue: "expired" };
      if (members.length >= limit) return { issue: "full" };
      const preview = { name: state.name, inviter: creator.name, memberCount: members.length };
      if (action === "preview") return { preview };
      if (input.epoch !== epoch || input.name !== preview.name || input.inviter !== preview.inviter ||
          input.memberCount !== preview.memberCount) return { issue: "changed" };
      const display = request.auth?.token.name;
      const member: Member = {
        uid, membershipId: randomUUID(), role: "member", name: validName(display) ? display.trim() : "Участник",
      };
      tx.create(roster.doc(uid), member);
      tx.update(roster.doc(creator.uid), { invitation: FieldValue.delete() });
      tx.update(invitation!.ref, { usedBy: uid, token: FieldValue.delete() });
      tx.set(userRef, { familyId: ref.id, membershipId: member.membershipId, epoch: randomUUID() }, { merge: true });
      tx.update(ref, { memberCount: members.length + 1, revision: state.revision + 1 });
      return { joined: true, family: {
        id: ref.id, name: state.name, memberCount: members.length + 1,
        ownerUid: state.ownerUid, revision: state.revision + 1,
        members: visibleMembers([...members, member], member, Date.now()),
      } };
    }
    if (!me || me.membershipId !== user.membershipId) denied();
    const current = () => ({
      family: {
        id: ref.id, name: state.name, ownerUid: state.ownerUid, memberCount: members.length,
        revision: state.revision, members: visibleMembers(members, me, Date.now()),
      },
    });
    if (replay) {
      recordAttempt();
      return { ...current(), joined: true };
    }
    if (action === "get") {
      recordAttempt();
      return current();
    }
    if (action === "create") {
      recordAttempt();
      return current();
    }
    if (input.membershipId !== me.membershipId || input.revision !== state.revision) {
      recordAttempt();
      return { ...current(), stale: true };
    }
    const target = members.find(m => m.membershipId === input.target);
    if (action === "invite") {
      if (members.length >= limit) {
        recordAttempt();
        return { issue: "full" };
      }
      const active = activeInvite(me, Date.now());
      const existing = active && await tx.get(invitations.doc(active.id));
      recordAttempt();
      const time = Date.now();
      if (active && active.expiresAt > time) {
        const token = existing?.get("token");
        if (!token || existing?.get("membershipId") !== me.membershipId || existing.get("familyId") !== ref.id) denied();
        return { ...current(), invitation: { token, remainingMs: active.expiresAt - time } };
      }
      const token = randomBytes(32).toString("hex");
      const id = createHash("sha256").update(token).digest("hex");
      if (me.invitation) tx.update(invitations.doc(me.invitation.id), { token: FieldValue.delete() });
      me.invitation = { id, expiresAt: time + lifetime };
      tx.create(invitations.doc(id), { token, familyId: ref.id, membershipId: me.membershipId,
        expiresAt: me.invitation.expiresAt, createdAt: time });
      tx.update(roster.doc(uid), { invitation: me.invitation });
      return { ...current(), invitation: { token, remainingMs: lifetime } };
    }
    if (action === "revoke") {
      recordAttempt();
      if (!target || (target !== me && me.role !== "owner")) return { forbidden: true };
      if (!target.invitation || target.invitation.id !== input.inviteId) return { ...current(), stale: true };
      tx.delete(invitations.doc(target.invitation.id));
      tx.update(roster.doc(target.uid), { invitation: FieldValue.delete() });
      delete target.invitation;
      return current();
    }
    if (action === "leave" ? me.role !== "member" : action !== "profile" && me.role !== "owner") {
      recordAttempt();
      return { forbidden: true };
    }

    if (action === "transfer" || action === "remove") {
      if (!target || target.role !== "member") {
        recordAttempt();
        return { forbidden: true };
      }
    }
    const nextEpoch = randomUUID();
    const affected = action === "delete" ? members : action === "remove" ? [target!] : action === "leave" ? [me] : [];
    const bindings = await Promise.all(affected.map(m => tx.get(db.collection("users").doc(m.uid))));
    recordAttempt();
    for (const [index, binding] of bindings.entries()) {
      if (binding.get("familyId") !== ref.id || binding.get("membershipId") !== affected[index].membershipId) denied();
      tx.update(binding.ref, {
        familyId: FieldValue.delete(), membershipId: FieldValue.delete(), epoch: nextEpoch,
      });
      tx.delete(roster.doc(affected[index].uid));
      const invite = affected[index].invitation;
      if (invite) tx.delete(invitations.doc(invite.id));
    }

    state.revision++;
    if (action === "delete") {
      tx.update(ref, { status: "closed", closedAt: FieldValue.serverTimestamp(), memberCount: 0,
        ownerUid: FieldValue.delete(), name: FieldValue.delete(), revision: state.revision });
      return { epoch: nextEpoch, family: null };
    }
    if (action === "leave") {
      tx.update(ref, {revision:state.revision, memberCount:members.length - 1});
      return {epoch:nextEpoch, family:null};
    }
    if (action === "remove") members.splice(members.indexOf(target!), 1);
    if (action === "transfer") {
      me.role = "member";
      target!.role = "owner";
      state.ownerUid = target!.uid;
      tx.update(roster.doc(uid), { role: me.role });
      tx.update(roster.doc(target!.uid), { role: target!.role });
    }
    if (action === "rename") state.name = input.name;
    if (action === "profile") {
      me.name = input.name;
      tx.update(roster.doc(uid), { name: me.name });
    }
    tx.update(ref, { name: state.name, ownerUid: state.ownerUid, revision: state.revision, memberCount: members.length });
    return current();
  }, { maxAttempts: 3 });
  if ("forbidden" in result) denied();
  if ("malformed" in result) invalid();
  return result;
});
