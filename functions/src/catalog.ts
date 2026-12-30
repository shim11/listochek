import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { DocumentReference, Transaction } from "firebase-admin/firestore";
import { HttpsError } from "firebase-functions/v2/https";

export const uuid = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;
export const userId = /^user:[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;
function ids(file: string) {
  return readFileSync(join(__dirname, "../catalog", file + ".tsv"), "utf8").split(/\r?\n/)
    .filter(line => line && !line.startsWith("#")).map(line => line.split("\t")[0]);
}
export const products = new Set([...ids("base"), ...ids("il")]);
const categories = new Set(ids("categories"));
export const key = (name: string) => name.normalize("NFC").replace(/[\s\p{Z}\u0085]+/gu, " ")
  .trim().toLowerCase().normalize("NFC");
export const hash = (value: string) => createHash("sha256").update(value).digest("hex");

type Change = {
  kind: "product" | "category" | "preference" | "alias";
  id: string;
  name?: string | null;
  category?: string | null;
  remove?: boolean;
};
type Request = {
  familyId: string; membershipId: string; clientId: string;
  after?: number; sequence?: number; operationId?: string; initial?: boolean; changes?: Change[];
};
type RecordData = { deleted?: boolean; name?: string | null; category?: string | null; redirect?: string };
type Event = (Change & { from?: string }) | { kind: "delete"; id: string; from?: string };
function invalid(): never {
  throw new HttpsError("invalid-argument", "Invalid catalog request");
}
export function fields(value: object, required: string[], optional: string[] = []) {
  if (!value || typeof value !== "object" || Array.isArray(value) ||
      required.some(k => !Object.hasOwn(value, k)) ||
      Object.keys(value).some(k => !required.includes(k) && !optional.includes(k))) invalid();
}
export function label(name: unknown) {
  if (typeof name !== "string" || !key(name) || name.length > 120 || /[\p{Cc}\p{Cs}]/u.test(name)) invalid();
}
export function validateCatalog(data: Request) {
  const common = ["protocol", "familyId", "membershipId", "clientId"];
  if (typeof data.familyId !== "string" || !/^[a-zA-Z0-9]{20}$/.test(data.familyId) ||
      typeof data.membershipId !== "string" || !uuid.test(data.membershipId) ||
      typeof data.clientId !== "string" || !uuid.test(data.clientId)) invalid();
  if (data.after !== undefined) {
    fields(data, [...common, "after"]);
    if (!Number.isSafeInteger(data.after) || data.after < 0) invalid();
    return;
  }
  fields(data, [...common, "operationId", "sequence", "initial", "changes"]);
  if (!Number.isSafeInteger(data.sequence) || data.sequence! < 1 ||
      typeof data.operationId !== "string" || !uuid.test(data.operationId) ||
      typeof data.initial !== "boolean" || !Array.isArray(data.changes) ||
      !data.changes.length || data.changes.length > 40) invalid();
  for (const change of data.changes) {
    if (typeof change?.id !== "string") invalid();
    const { kind, id, name, category } = change;
    if (kind === "category" || kind === "product") {
      fields(change, ["kind", "id", "name"]);
      if (!userId.test(id)) invalid();
      label(name);
    } else {
      if (!products.has(id) && !userId.test(id)) invalid();
      if (kind === "alias") {
        fields(change, ["kind", "id", "name", "remove"]);
        label(name);
        if (typeof change.remove !== "boolean") invalid();
      } else if (kind === "preference") {
        fields(change, ["kind", "id"], ["name", "category"]);
        if (name === undefined && category === undefined) invalid();
        if (name != null) label(name);
        if (category != null && (typeof category !== "string" ||
            (!categories.has(category) && !userId.test(category)))) invalid();
      } else invalid();
    }
  }
}

export async function catalogExchange(tx: Transaction, family: DocumentReference, uid: string,
                                      data: Request, digest: string) {
  const meta = family.collection("sync").doc("catalog");
  const list = family.collection("sync").doc("list");
  const clients = family.collection("catalogClients").doc(data.clientId);
  const pages = family.collection("catalogPages");
  const [state, client] = await tx.getAll(meta, clients);
  const revision = state.get("catalogRevision") ?? 0;
  if (client.exists && (client.get("uid") !== uid || client.get("membershipId") !== data.membershipId))
    throw new HttpsError("permission-denied", "Client belongs to another membership");
  if (data.after !== undefined) {
    if (data.after > revision) invalid();
    const result = await tx.get(pages.where("revision", ">", data.after).orderBy("revision").limit(8));
    return { protocol: 3, revision, pages: result.docs.map(doc => doc.data()) };
  }
  const previous = client.get("sequence") ?? 0;
  if (data.sequence === previous) {
    if (digest !== client.get("hash")) invalid();
    return { protocol: 3, revision, operationId: data.operationId, accepted: client.get("revision") };
  }
  if (data.sequence !== previous + 1) throw new HttpsError("out-of-range", "Outdated catalog sequence");

  const existingList = await tx.get(list);
  // All reads precede writes. The cache also resolves dependencies inside the current batch.
  const records = family.collection("catalogRecords");
  const cache = new Map<string, RecordData>();
  const dirty = new Set<string>();
  const events: Event[] = [];
  const rejectedNames = new Map<string, string>();
  async function read(path: string): Promise<RecordData> {
    if (!cache.has(path)) cache.set(path, (await tx.get(records.doc(path))).data() ?? {});
    return cache.get(path)!;
  }
  function write(path: string, record: RecordData) {
    cache.set(path, record);
    dirty.add(path);
  }
  async function resolve(kind: string, id: string) {
    const record = await read(kind + "-" + id);
    return record.redirect ?? id;
  }
  function addAlias(id: string, name: string, remove: boolean) {
    events.push({ kind: "alias", id, name, remove });
  }
  function replaceName(id: string, previous: string, next: string) {
    if (key(previous) === key(next)) return;
    addAlias(id, next, true);
    addAlias(id, previous, false);
  }
  for (const change of data.changes!) {
    const { kind, name, category } = change;
    const type = kind === "category" ? kind : "product";
    const original = change.id;
    let id = await resolve(type, original);
    const path = type + "-" + id;
    const current = await read(path);
    if (current.deleted) {
      events.push({kind:"delete", id, ...(original !== id ? {from:original} : {})});
      continue;
    }
    if (kind === "product" || kind === "category") {
      const index = type + "-name-" + hash(key(name!));
      const owner = (await read(index)).redirect;
      if (!current.name && owner) {
        id = owner;
        write(path, { redirect: id });
      } else if (!current.name || (!data.initial && (!owner || owner === id))) {
        if (current.name && key(current.name) !== key(name!))
          write(type + "-name-" + hash(key(current.name)), {});
        if (kind === "product" && current.name && current.name !== name) {
          replaceName(id, current.name, name!);
          const prefPath = "preference-" + id;
          const preference = { ...await read(prefPath), name };
          write(prefPath, preference);
          events.push({ kind: "preference", id, ...preference });
        }
        write(path, { ...current, name });
        write(index, { redirect: id });
      } else if (kind === "product" && !data.initial) {
        rejectedNames.set(id, name!);
      }
      events.push({ kind, id, name: (await read(type + "-" + id)).name,
        ...(original !== id ? { from: original } : {}) });
      continue;
    }
    if (!products.has(id) && !current.name) invalid();
    if (kind === "alias") {
      // Older clients send the two alias changes of a promotion explicitly.
      const rejected = rejectedNames.get(id);
      if (rejected && (change.remove ? key(name!) === key(rejected) : key(name!) === key(current.name!)))
        continue;
      addAlias(id, name!, change.remove!);
      continue;
    }
    const prefPath = "preference-" + id;
    const preference = await read(prefPath);
    if (name !== undefined) {
      if (rejectedNames.has(id)) {
        if (preference.name === undefined) preference.name = null;
      } else if (!data.initial || !preference.name) {
        if (!data.initial && products.has(id) && preference.name && name)
          replaceName(id, preference.name, name);
        preference.name = name;
      }
      else if (name && key(name) !== key(preference.name)) addAlias(id, name, false);
    }
    if (category !== undefined && (!data.initial || !preference.category)) {
      const target = category && await resolve("category", category);
      if (target && !categories.has(target) && !(await read("category-" + target)).name) invalid();
      preference.category = target;
    }
    write(prefPath, preference);
    events.push({ kind, id, ...preference });
  }
  for (const path of dirty) tx.set(records.doc(path), cache.get(path)!);
  const accepted = revision + 1;
  tx.create(pages.doc(String(accepted)), { revision: accepted, events });
  tx.set(meta, { catalogRevision: accepted });
  if (existingList.exists) tx.update(list, { catalogRevision: accepted });
  tx.set(clients, { uid, membershipId: data.membershipId, sequence: data.sequence, hash: digest, revision: accepted });
  return { protocol: 3, revision: accepted, operationId: data.operationId, accepted };
}
