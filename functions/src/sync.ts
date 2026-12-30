import { createHash, randomUUID } from "node:crypto";
import { getApp } from "firebase-admin/app";
import { getFirestore, FieldValue } from "firebase-admin/firestore";
import { HttpsError, onCall } from "firebase-functions/v2/https";

import { catalogExchange, validateCatalog, userId } from "./catalog";
import { setsExchange, validateSets } from "./sets";

const maxItems = 200;
const maxSnapshotBytes = 900 * 1024;
const uuid = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;
const identity = ["productId", "name", "key", "categoryId", "categoryName", "setId", "setName", "ingredientId"];
const fields = [...identity, "quantity", "unit", "note", "purchased", "order"];
type Row = {
  id: string; productId: string|null; name: string; key: string; categoryId: string; categoryName: string;
  setId: string|null; setName: string|null; ingredientId: string|null; quantity: string|null;
  unit: string|null; note: string|null; purchased: boolean; order: number;
  eventId: string|null; versions: Record<string, number>; revision: number; writer?: string; prior?: number;
};
type Operation = { operationId: string; base: number; type: string; items?: Row[]; ids?: string[]; id?: string; fields?: Partial<Row>; cutoff?: number; source?: string; fresh?: string[] };

function invalid(): never { throw new HttpsError("invalid-argument", "Invalid sync request"); }
function capacity(): never { throw new HttpsError("failed-precondition", "List capacity reached"); }
function object(value: unknown, keys: string[]) {
  if (!value || typeof value !== "object" || Array.isArray(value) ||
      Object.keys(value).length !== keys.length || !keys.every(k => Object.hasOwn(value, k))) invalid();
}
function text(value: unknown, max = 120) {
  if (typeof value !== "string" || !value.trim() || value.length > max || /[\p{Cc}\p{Cs}]/u.test(value)) invalid();
}
function id(value: unknown) {
  if (typeof value !== "string" || !uuid.test(value)) invalid();
}
function validateFields(row: Record<string, unknown>, partial: boolean) {
  const keys = Object.keys(row);
  if (!keys.length || keys.some(k => !fields.includes(k))) invalid();
  if (partial && identity.some(k => keys.includes(k)) && !identity.every(k => keys.includes(k))) invalid();
  for (const key of keys) {
    const value = row[key];
    if (key === "purchased") {
      if (typeof value !== "boolean") invalid();
    } else if (key === "order") {
      if (!Number.isSafeInteger(value)) invalid();
    } else if (value === null && ["productId","quantity","unit","note","setId","setName","ingredientId"].includes(key)) {
      continue;
    } else {
      text(value, key === "note" ? 500 : key === "key" ? 256 : 120);
      if (key === "quantity" && (!/^\d{1,32}([,.\/]\d{1,32})?$/.test(String(value)) ||
          String(value).split("/").some(part => !Number(part.replace(",","."))))) invalid();
    }
  }
  if ("key" in row) {
    const key = String(row.key);
    if (!/^(builtin|name):.+/.test(key)) invalid();
    if (key.startsWith("builtin:") && (!row.productId || key !== "builtin:" + row.productId)) invalid();
  }
  if (!row.setId && (row.ingredientId || row.setName)) invalid();
}
function validate(data: any): Operation[] {
  const sequenced = data.protocol === 2;
  object(data, ["protocol","familyId","membershipId","operations", ...(sequenced ? ["clientId","sequence"] : []), ...("recover" in data ? ["recover"] : [])]);
  if (sequenced) {
    id(data.clientId);
    if (!Number.isSafeInteger(data.sequence) || data.sequence < 1) invalid();
  }
  if ((!sequenced && data.protocol !== 1) || typeof data.familyId !== "string" || !/^[a-zA-Z0-9]{20}$/.test(data.familyId)) invalid();
  id(data.membershipId);
  const ops = data.operations;
  if (!Array.isArray(ops) || !ops.length || ops.length > 20) invalid();
  const seen = new Set<string>();
  for (const op of ops) {
    const common = ["operationId","type","base"];
    if (op?.type === "import" || op?.type === "add") {
      object(op, [...common,"items"]);
      if (!Array.isArray(op.items) || op.items.length > maxItems ||
          (op.type === "add" ? op.items.length !== 1 : ops.length !== 1)) invalid();
      const ids = new Set<string>();
      for (const row of op.items) {
        object(row, ["id", ...fields]);
        const {id: target, ...values} = row;
        id(target);
        if (ids.has(target)) invalid();
        ids.add(target);
        validateFields(values, false);
      }
    } else if (op?.type === "clear" || op?.type === "undo") {
      if (!sequenced || ops.length !== 1) invalid();
      const undo = op.type === "undo";
      object(op, [...common, "ids", ...(undo ? ["source", "fresh"] : ["cutoff"])]);
      if (!Array.isArray(op.ids) || !op.ids.length || op.ids.length > maxItems ||
          new Set(op.ids).size !== op.ids.length) invalid();
      op.ids.forEach(id);
      if (undo) {
        id(op.source);
        if (op.source === op.operationId || !Array.isArray(op.fresh) || op.fresh.length !== op.ids.length ||
            new Set([...op.ids, ...op.fresh]).size !== 2 * op.ids.length) invalid();
        op.fresh.forEach(id);
      } else if (!Number.isSafeInteger(op.cutoff) || op.cutoff < 0 || op.cutoff > op.base) invalid();
    } else if (op?.type === "order") {
      object(op, [...common,"ids"]);
      if (!Array.isArray(op.ids) || !op.ids.length || op.ids.length > maxItems ||
          new Set(op.ids).size !== op.ids.length) invalid();
      op.ids.forEach(id);
    } else if (op?.type === "patch") {
      object(op, [...common,"id","fields"]);
      id(op.id);
      if (!op.fields || typeof op.fields !== "object" || Array.isArray(op.fields)) invalid();
      validateFields(op.fields, true);
    } else if (op?.type === "delete") {
      object(op, [...common,"id"]);
      id(op.id);
    } else invalid();
    id(op.operationId);
    if (seen.has(op.operationId) || !Number.isSafeInteger(op.base) || op.base < 0) invalid();
    seen.add(op.operationId);
  }
  if ("recover" in data && (!sequenced || ops.length !== 1 || ops[0].type !== "add" ||
      typeof data.recover !== "string" || !/^[a-f0-9]{64}$/.test(data.recover))) invalid();
  return ops;
}

const normalize = (s: string) => s.normalize("NFC").trim().replace(/\s+/gu," ").toLowerCase();
function measure(row: Row) {
  const unit = normalize(row.unit ?? "").replace(/\.$/,"");
  const groups = new Map([["кг","г"], ["л","мл"], ["гр","г"], ["штука","шт"], ["штук","шт"], ["упаковка","уп"]]);
  const group = groups.get(unit) ?? unit;
  const [whole, fraction = ""] = (row.quantity ?? "0").split(/[,.\/]/);
  const ratio = row.quantity?.includes("/");
  const value = BigInt(ratio ? whole : whole + fraction) * (unit === "кг" || unit === "л" ? 1000n : 1n);
  const divisor = ratio ? BigInt(fraction) : 10n ** BigInt(fraction.length);
  return { group, value, divisor };
}
function compatible(a: Row, b: Row) {
  if (a.key !== b.key || a.setId || b.setId) return false;
  if (a.note && b.note && normalize(a.note) !== normalize(b.note)) return false;
  return measure(a).group === measure(b).group || (!a.unit && !a.quantity) || (!b.unit && !b.quantity);
}
function combine(a: Row, b: Row) {
  const first = measure(a);
  const second = measure(b);
  const take = second.value * first.divisor > first.value * second.divisor || (!a.unit && !a.quantity);
  return {
    quantity: take ? b.quantity : a.quantity, unit: take ? b.unit : a.unit,
    note: a.note ?? b.note, purchased: a.purchased && b.purchased,
  };
}
function digest(value: unknown): string {
  return createHash("sha256").update(JSON.stringify(value, (_, obj) =>
    obj && typeof obj === "object" && !Array.isArray(obj) ?
      Object.fromEntries(Object.entries(obj).sort(([a],[b]) => a.localeCompare(b))) : obj)).digest("hex");
}

export const familySync = onCall({
  region: "me-west1", minInstances: 0, maxInstances: 2, concurrency: 4,
  memory: "256MiB", cpu: 1, timeoutSeconds: 30, enforceAppCheck: false,
}, async request => {
  const uid = request.auth?.uid;
  if (!uid) throw new HttpsError("unauthenticated", "Sign in required");
  if (uid.includes("/") || uid === "." || uid === ".." || request.rawRequest.rawBody.length > 256*1024) invalid();
  const catalog = request.data?.protocol === 3;
  const sets = request.data?.protocol === 4;
  const ops = catalog || sets ? [] : validate(request.data);
  if (sets) validateSets(request.data);
  if (catalog) validateCatalog(request.data);
  const {familyId, membershipId, protocol, clientId, sequence} = request.data;
  const sequenced = protocol === 2;
  const {recover, ...batch} = request.data;
  const batchHash = digest(batch);
  if (recover !== undefined && recover !== batchHash) invalid();
  const db = getFirestore();
  const demo = process.env.FUNCTIONS_EMULATOR === "true" &&
    getApp().options.projectId === "demo-listochek" && process.env.LISTOCHEK_TEST_PILOT !== "true";
  if (!demo && ((!catalog && !sets && protocol !== 2) || request.auth?.token.firebase.sign_in_provider !== "google.com"))
    throw new HttpsError("permission-denied", "Pilot access required");
  const family = db.doc("families/" + familyId);
  const state = family.collection("sync").doc("list");
  const quota = db.collection(catalog || sets ? "catalogQuotas" : "syncQuotas").doc(uid);
  const diagnostic = process.env.FUNCTIONS_EMULATOR === "true";
  const trace = diagnostic ? createHash("sha256").update(ops[0]?.operationId ?? clientId).digest("hex").slice(0, 12) : "";
  const started = Date.now();
  if (diagnostic) console.info("ListochekSync event=start op=" + trace + " atMs=" + started);
  let attemptsCount = 0;
  const result = await db.runTransaction(async tx => {
    ++attemptsCount;
    if (!demo) {
      const pilot = (await tx.get(db.doc("syncAccess/pilot"))).data();
      if (!pilot || pilot.familyId !== familyId || !Object.hasOwn(pilot.members ?? {}, uid) ||
          pilot.members[uid] !== membershipId)
        throw new HttpsError("permission-denied", "Pilot access required");
    }
    const [limit, user, parent, member] = await tx.getAll(quota, db.doc("users/"+uid), family,
      family.collection("members").doc(uid));
    const now = Date.now();
    const attempts = (limit.get("attempts") ?? []).filter((t: number) => t > now - 60000);
    if (attempts.length >= 30) throw new HttpsError("resource-exhausted","Retry later");
    const charge = () => tx.set(quota, {attempts: [...attempts, now]});
    if (user.get("familyId") !== familyId || user.get("membershipId") !== membershipId ||
        parent.get("status") !== "active" || parent.get("protocolVersion") !== 1 ||
        member.get("uid") !== uid || member.get("membershipId") !== membershipId ||
        !["member", "owner"].includes(member.get("role"))) {
      if (demo) charge();
      return null;
    }
    if (sets) {
      const reply = await setsExchange(tx, family, uid, request.data, batchHash);
      charge();
      return reply;
    }
    if (catalog) {
      const reply = await catalogExchange(tx, family, uid, request.data, batchHash);
      charge();
      return reply;
    }
    const meta = await tx.get(state);
    if (meta.exists && (meta.get("protocol") !== 1 || meta.get("initialized") !== true)) invalid();
    const catalogRevision = meta.exists ? meta.get("catalogRevision") ?? 0 :
      (await tx.get(family.collection("sync").doc("catalog"))).get("catalogRevision") ?? 0;
    const setRevision = meta.exists ? meta.get("setRevision") ?? 0 :
      (await tx.get(family.collection("sync").doc("sets"))).get("revision") ?? 0;
    // A client advances only after committing the previous reply locally.
    const checkpoint = sequenced ? await tx.get(family.collection("clients").doc(clientId)) : null;
    const previous = checkpoint?.get("sequence") ?? 0;
    if (checkpoint?.exists && (checkpoint.get("uid") !== uid || checkpoint.get("membershipId") !== membershipId))
      throw new HttpsError("permission-denied", "Client belongs to another membership");
    if (sequenced && (sequence < previous || sequence > previous + 1))
      throw new HttpsError("out-of-range", "Outdated client sequence");
    if (sequenced && previous === 0 && ops[0].type !== "import") invalid();
    const receipts = sequenced ? [] : await tx.getAll(...ops.map(op => family.collection("receipts").doc(op.operationId)));
    const snapshot = meta.get("snapshot");
    const initial: Row[] = snapshot ? JSON.parse(snapshot) : meta.exists ?
      (await tx.get(family.collection("items"))).docs.map(d => {
        const {updatedAt, ...values} = d.data();
        return values as Row;
      }) : [];
    const rows = new Map(initial.map(row => [row.id, row]));
    let eventRevision = meta.get("eventRevision") ?? 0;
    const ordered = () => [...rows.values()].sort((a,b) => a.order-b.order || a.id.localeCompare(b.id));
    const response = (revision: number, acknowledgements: unknown[]) =>
      ({protocol, revision, eventRevision, catalogRevision, setRevision, acknowledgements, items:ordered()});
    if (sequenced && sequence === previous) {
      if (checkpoint!.get("hash") !== batchHash) invalid();
      charge();
      return response(meta.get("revision"), checkpoint!.get("acknowledgements"));
    }
    // Only a new sequence may advance the list. Exact import retries already returned the saved ACK.
    if (sequenced && previous > 0 && ops[0].type === "import") invalid();
    const targets = new Set(ops.flatMap(op => op.items?.map(row => row.id) ?? op.ids ?? [op.id!]));
    const retired = new Map<string,string|null>();
    const deleted = new Map<string, FirebaseFirestore.DocumentSnapshot>();
    for (const op of ops) for (const key of op.fresh ?? []) targets.add(key);
    if (targets.size) {
      const docs = await tx.getAll(...[...targets].map(key => family.collection("retired").doc(key)));
      for (const doc of docs) if (doc.exists) {
        retired.set(doc.id, doc.get("alias"));
        if (doc.get("removed")) deleted.set(doc.id, doc);
      }
    }
    // A list mutation and product removal must conflict even when the list
    // was empty at the start of both transactions. Include undo and legacy IDs.
    const refs = new Set<string>();
    for (const op of ops) {
      for (const row of op.items ?? []) if (row.productId) refs.add(row.productId);
      if (op.fields?.productId) refs.add(op.fields.productId);
      if (op.type === "undo") for (const key of op.ids!) {
        const product = deleted.get(key)?.get("removed")?.productId;
        if (product) refs.add(product);
      }
    }
    const unavailable = new Set<string>();
    const records = family.collection("catalogRecords");
    for (const id of refs) {
      if (!userId.test(id)) continue;
      const source = (await tx.get(records.doc("product-"+id))).data();
      const product = source?.redirect ? (await tx.get(records.doc("product-"+source.redirect))).data() : source;
      if (product?.deleted) unavailable.add(id);
    }
    // A delayed delivery must not take the still available sequence after space is freed.
    const cancelled: string[] = checkpoint?.get("cancelled") ?? [];
    if (!Array.isArray(cancelled) || cancelled.some(hash => !/^[a-f0-9]{64}$/.test(hash))) invalid();
    if (recover !== undefined) {
      if (!checkpoint?.exists || !meta.exists || !Number.isSafeInteger(previous) || previous < 1 ||
          !/^[a-f0-9]{64}$/.test(checkpoint.get("hash")) ||
          !Array.isArray(checkpoint.get("acknowledgements")) ||
          !Number.isSafeInteger(meta.get("revision")) || meta.get("revision") < previous ||
          !Array.isArray(initial) || rows.size !== initial.length || rows.size > maxItems) invalid();
      const candidate = ops[0].items![0];
      if (rows.has(candidate.id) || retired.has(candidate.id)) invalid();
      if (!cancelled.includes(batchHash)) {
        if (rows.size !== maxItems || ordered().some(row => compatible(row, candidate))) capacity();
        if (cancelled.length >= 200) capacity();
        tx.update(checkpoint.ref, {cancelled: [...cancelled, batchHash]});
      }
      charge();
      return {...response(meta.get("revision"), []), cancellation: {
        clientId, sequence, hash: batchHash, operationId: ops[0].operationId, id: candidate.id,
      }};
    }
    if (cancelled.includes(batchHash)) invalid();
    let revision = meta.get("revision") ?? 0;
    let advanced = false;

    const changed = new Set<string>();
    const retire = (key: string, alias: string|null) => {
      retired.set(key, alias);
      tx.create(family.collection("retired").doc(key), {alias, revision});
    };
    const update = (row: Row, patch: Partial<Row>, purchase: boolean) => {
      const versions = {...row.versions};
      for (const key of Object.keys(patch)) versions[key] = revision;
      const eventId = patch.purchased === false ? null :
        purchase && patch.purchased && !row.purchased ? randomUUID() : row.eventId ?? null;
      if (row.eventId && !eventId) {
        eventRevision = revision;
        tx.create(family.collection("events").doc(randomUUID()), {revision, cancel:row.eventId});
      } else if (eventId && !row.eventId) {
        eventRevision = revision;
        const {versions: _, revision: __, ...item} = row;
        tx.create(family.collection("events").doc(eventId), {
          revision, eventId, time:now, item:{...item, ...patch, purchased:true, eventId},
        });
      }
      // Для офлайн-очистки различаем собственные последовательные изменения и чужие.
      const prior = row.writer === clientId && sequenced ? row.prior ?? 0 : row.revision ?? 0;
      rows.set(row.id, {...row, ...patch, eventId, versions, revision, writer:clientId ?? "", prior});
      changed.add(row.id);
    };
    const acknowledgements = ops.map((op, index) => {
      const receipt = receipts[index];
      const hash = digest({uid, membershipId, op});
      if (receipt?.exists) {
        if (receipt.get("hash") !== hash) invalid();
        return receipt.get("ack");
      }
      advanced = true;
      if ((!meta.exists && op.type !== "import") || op.base > revision) invalid();
      ++revision;
      const aliases: Record<string,string> = {};
      const ignored: string[] = [];
      if (op.items) {
        let order = Math.min(0, ...Array.from(rows.values(), r => r.order)) - op.items.length;
        if (!Number.isSafeInteger(order)) capacity();
        for (const candidate of [...op.items].sort((a,b) => a.order-b.order)) {
          if (candidate.productId && unavailable.has(candidate.productId)) {
            ignored.push(candidate.id);
            continue;
          }
          if (retired.has(candidate.id)) {
            const alias = retired.get(candidate.id);
            if (alias && rows.has(alias)) aliases[candidate.id] = alias;
            else ignored.push(candidate.id);
            continue;
          }
          const current = rows.get(candidate.id);
          if (current) {
            if (op.type === "import" && compatible(current,candidate)) update(current, combine(current,candidate), false);
            else ignored.push(candidate.id);
            continue;
          }
          const match = ordered().find(row => compatible(row,candidate));
          if (match) {
            aliases[candidate.id] = match.id;
            retire(candidate.id, match.id);
            update(match, combine(match,candidate), false);
          } else {
            if (rows.size >= maxItems) {
              if (sequenced && ops.length === 1 && op.type === "add")
                throw new HttpsError("failed-precondition", "List full", {fullHash: batchHash});
              capacity();
            }
            const {id, ...values} = candidate;
            update({id, eventId:null, versions:{}, purchased:false} as Row, {...values, order:order++}, false);
          }
        }
      } else if (op.type === "clear") {
        for (const key of op.ids!) {
          const row = rows.get(key);
          if (!row || retired.has(key) || (row.revision > op.cutoff! &&
              (row.writer !== clientId || (row.prior ?? row.revision) > op.cutoff!))) {
            ignored.push(key);
            continue;
          }
          rows.delete(key);
          changed.add(key);
          retired.set(key, null);
          tx.create(family.collection("retired").doc(key), {
            alias:null, revision, uid, membershipId, clientId, source:op.operationId, removed:row,
          });
        }
      } else if (op.type === "undo") {
        for (const [index, key] of op.ids!.entries()) {
          const doc = deleted.get(key);
          const fresh = op.fresh![index];
          const row: Row | undefined = doc?.get("removed");
          if (!row || (row.productId && unavailable.has(row.productId)) || doc!.get("alias") !== null || doc!.get("uid") !== uid ||
              doc!.get("membershipId") !== membershipId || doc!.get("clientId") !== clientId ||
              doc!.get("source") !== op.source || rows.has(fresh) || retired.has(fresh) ||
              rows.size >= maxItems || [...rows.values()].some(other => compatible(other,row) ||
                (row.setId && row.setId === other.setId && row.ingredientId === other.ingredientId))) {
            ignored.push(key);
            continue;
          }
          // Старый UUID остаётся закрыт для запоздалых patch/delete и всех его aliases.
          tx.update(doc!.ref, {removed:FieldValue.delete(), restored: fresh});
          rows.set(fresh, {...row, id:fresh, writer:clientId, prior:0, revision});
          changed.add(fresh);
        }
      } else if (op.ids) {
        const ids = [...new Set(op.ids.map(key => retired.get(key) ?? key))].filter(key => rows.has(key));
        const included = new Set(ids);
        const current = ordered();
        let index = 0;
        // Only replace the supplied slots. Concurrent additions retain their position.
        const reordered = current.map(row => included.has(row.id) ? rows.get(ids[index++])! : row);
        reordered.forEach((row, order) => {
          if (row.order !== order) update(row, {order}, false);
        });
      } else {
        const target = retired.get(op.id!) ?? op.id!;
        const row = rows.get(target);
        if (row && target !== op.id) aliases[op.id!] = target;
        if (!row) {
          ignored.push(op.id!);
          if (!retired.has(op.id!)) retire(op.id!,null);
        } else if (op.type === "delete") {
          rows.delete(row.id);
          changed.add(row.id);
          retire(row.id,null);
        } else if (op.fields?.productId && unavailable.has(op.fields.productId)) {
          ignored.push(op.id!);
        } else update(row,op.fields!,true);
      }
      const ack = {operationId:op.operationId, revision, aliases, ignored};
      if (receipt) tx.create(receipt.ref, {hash, ack});
      return ack;
    });
    charge();
    if (advanced) {
      const snapshot = JSON.stringify(ordered());
      if (Buffer.byteLength(snapshot) > maxSnapshotBytes) capacity();
      if (checkpoint) tx.set(checkpoint.ref, {uid, membershipId, sequence, hash:batchHash, acknowledgements});
      tx.set(state, {protocol:1, initialized:true, revision, eventRevision, catalogRevision, setRevision,
        ...(sequenced ? {} : {legacyWriter:true}), snapshot, updatedAt:FieldValue.serverTimestamp()}, {merge:true});
      for (const key of changed) {
        const ref = family.collection("items").doc(key);
        const row = rows.get(key);
        if (row) tx.set(ref, {...row, updatedAt:FieldValue.serverTimestamp()});
        else tx.delete(ref);
      }
    }
    return response(revision, acknowledgements);
  }, {maxAttempts:3}).finally(() => {
    if (diagnostic) console.info(`ListochekSync event=transaction op=${trace} attempts=${attemptsCount} durationMs=${Date.now()-started}`);
  });
  if (!result) throw new HttpsError("permission-denied","Active membership required");
  return result;
});
