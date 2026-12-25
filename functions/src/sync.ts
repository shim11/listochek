import { createHash, randomUUID } from "node:crypto";
import { getFirestore, FieldValue } from "firebase-admin/firestore";
import { HttpsError, onCall } from "firebase-functions/v2/https";

const maxItems = 200;
const maxRetired = 512;
const maxReceipts = 1024;
const uuid = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;
const identity = ["productId", "name", "key", "categoryId", "categoryName", "setId", "setName", "ingredientId"];
const fields = [...identity, "quantity", "unit", "note", "purchased", "order"];
type Row = {
  id: string; productId: string|null; name: string; key: string; categoryId: string; categoryName: string;
  setId: string|null; setName: string|null; ingredientId: string|null; quantity: string|null;
  unit: string|null; note: string|null; purchased: boolean; order: number;
  eventId: string|null; versions: Record<string, number>; revision: number;
};
type Operation = { operationId: string; base: number; type: string; items?: Row[]; id?: string; fields?: Partial<Row> };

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
  object(data, ["protocol","familyId","membershipId","operations"]);
  if (data.protocol !== 1 || typeof data.familyId !== "string" || !/^[a-zA-Z0-9]{20}$/.test(data.familyId)) invalid();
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
  const ops = validate(request.data);
  const {familyId, membershipId} = request.data;
  const db = getFirestore();
  const family = db.doc("families/" + familyId);
  const state = family.collection("sync").doc("list");
  const quota = db.collection("syncQuotas").doc(uid);
  const result = await db.runTransaction(async tx => {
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
      charge();
      return null;
    }
    const meta = await tx.get(state);
    if (meta.exists && (meta.get("protocol") !== 1 || meta.get("initialized") !== true)) invalid();
    const receipts = await tx.getAll(...ops.map(op => family.collection("receipts").doc(op.operationId)));
    const active = await tx.get(family.collection("items"));
    const rows = new Map(active.docs.map(d => {
      const {updatedAt, ...values} = d.data();
      return [d.id, values as Row];
    }));
    const targets = new Set(ops.flatMap(op => op.items?.map(row => row.id) ?? [op.id!]));
    const retired = new Map<string,string|null>();
    if (targets.size) {
      const docs = await tx.getAll(...[...targets].map(key => family.collection("retired").doc(key)));
      for (const doc of docs) if (doc.exists) retired.set(doc.id, doc.get("alias"));
    }
    let revision = meta.get("revision") ?? 0;
    let count = meta.get("receipts") ?? 0;
    let dead = meta.get("retired") ?? 0;
    const changed = new Set<string>();
    const retire = (key: string, alias: string|null) => {
      if (++dead > maxRetired) capacity();
      retired.set(key, alias);
      tx.create(family.collection("retired").doc(key), {alias, revision});
    };
    const update = (row: Row, patch: Partial<Row>, purchase: boolean) => {
      const versions = {...row.versions};
      for (const key of Object.keys(patch)) versions[key] = revision;
      const eventId = patch.purchased === false ? null :
        purchase && patch.purchased && !row.purchased ? randomUUID() : row.eventId ?? null;
      rows.set(row.id, {...row, ...patch, eventId, versions, revision});
      changed.add(row.id);
    };
    const acknowledgements = ops.map((op, index) => {
      const receipt = receipts[index];
      const hash = digest({uid, membershipId, op});
      if (receipt.exists) {
        if (receipt.get("hash") !== hash) invalid();
        return receipt.get("ack");
      }
      if (++count > maxReceipts) capacity();
      if ((!meta.exists && op.type !== "import") || op.base > revision) invalid();
      ++revision;
      const aliases: Record<string,string> = {};
      const ignored: string[] = [];
      if (op.items) {
        let order = Math.min(0, ...Array.from(rows.values(), r => r.order)) - op.items.length;
        if (!Number.isSafeInteger(order)) capacity();
        for (const candidate of [...op.items].sort((a,b) => a.order-b.order)) {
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
          const match = [...rows.values()].find(row => compatible(row,candidate));
          if (match) {
            aliases[candidate.id] = match.id;
            retire(candidate.id, match.id);
            update(match, combine(match,candidate), false);
          } else {
            if (rows.size >= maxItems) capacity();
            const {id, ...values} = candidate;
            update({id, eventId:null, versions:{}, purchased:false} as Row, {...values, order:order++}, false);
          }
        }
      } else {
        const row = rows.get(op.id!);
        if (!row) {
          ignored.push(op.id!);
          if (!retired.has(op.id!)) retire(op.id!,null);
        } else if (op.type === "delete") {
          rows.delete(row.id);
          changed.add(row.id);
          retire(row.id,null);
        } else update(row,op.fields!,true);
      }
      const ack = {operationId:op.operationId, revision, aliases, ignored};
      tx.create(receipt.ref, {hash, ack});
      return ack;
    });
    charge();
    if (changed.size || count !== meta.get("receipts")) {
      tx.set(state, {protocol:1, initialized:true, revision, receipts:count, retired:dead, updatedAt:FieldValue.serverTimestamp()});
      for (const key of changed) {
        const ref = family.collection("items").doc(key);
        const row = rows.get(key);
        if (row) tx.set(ref, {...row, updatedAt:FieldValue.serverTimestamp()});
        else tx.delete(ref);
      }
    }
    return {protocol:1, revision, acknowledgements, items:[...rows.values()].sort((a,b) => a.order-b.order || a.id.localeCompare(b.id))};
  }, {maxAttempts:3});
  if (!result) throw new HttpsError("permission-denied","Active membership required");
  return result;
});
