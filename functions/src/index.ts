import { randomUUID } from "node:crypto";
import { initializeApp } from "firebase-admin/app";
import { getFirestore, FieldValue } from "firebase-admin/firestore";
import { HttpsError, onCall } from "firebase-functions/v2/https";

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
    if (key === "revision") {
      if (!Number.isSafeInteger(value) || Number(value) < 1) invalid();
    } else if (key === "name") {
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
  };
}

interface Member {
  uid: string;
  name: string;
  membershipId: string;
  role: "owner" | "member";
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
    const counter = action === "get" ? "getAttempts" : "attempts";
    const attempts: number[] = (user[counter] ?? []).filter((time: number) => time > now - 60_000);
    if (attempts.length >= (action === "get" ? 60 : 12)) {
      throw new HttpsError("resource-exhausted", "Try again later");
    }
    const recordAttempt = () => {
      tx.set(userRef, { [counter]: [...attempts, now] }, { merge: true });
    };

    if (!user.familyId) {
      recordAttempt();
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

    const ref = db.collection("families").doc(user.familyId);
    const roster = ref.collection("members");
    const [snapshot, rows] = await Promise.all([tx.get(ref), tx.get(roster.limit(limit + 1))]);
    const state = snapshot.data();
    const members = rows.docs.map(doc => doc.data() as Member);
    const me = members.find(member => member.uid === uid);
    if (state?.status !== "active" || state.protocolVersion !== 1 ||
        !me || me.membershipId !== user.membershipId || members.length > limit ||
        members.length !== state.memberCount || members.filter(m => m.role === "owner").length !== 1 ||
        !members.some(m => m.uid === state.ownerUid && m.role === "owner")) denied();

    const current = () => ({
      family: {
        id: ref.id, name: state.name, ownerUid: state.ownerUid, memberCount: members.length,
        revision: state.revision, members,
      },
    });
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
    if (action !== "profile" && me.role !== "owner") {
      recordAttempt();
      return { forbidden: true };
    }

    const target = members.find(m => m.membershipId === input.target);
    if (action === "transfer" || action === "remove") {
      if (!target || target.role !== "member") {
        recordAttempt();
        return { forbidden: true };
      }
    }
    const nextEpoch = randomUUID();
    const affected = action === "delete" ? members : action === "remove" ? [target!] : [];
    const bindings = await Promise.all(affected.map(m => tx.get(db.collection("users").doc(m.uid))));
    recordAttempt();
    for (const [index, binding] of bindings.entries()) {
      if (binding.get("familyId") !== ref.id || binding.get("membershipId") !== affected[index].membershipId) denied();
      tx.update(binding.ref, {
        familyId: FieldValue.delete(), membershipId: FieldValue.delete(), epoch: nextEpoch,
      });
      tx.delete(roster.doc(affected[index].uid));
    }

    state.revision++;
    if (action === "delete") {
      tx.update(ref, { status: "closed", closedAt: FieldValue.serverTimestamp(), memberCount: 0,
        ownerUid: FieldValue.delete(), name: FieldValue.delete(), revision: state.revision });
      return { epoch: nextEpoch, family: null };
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
  return result;
});
