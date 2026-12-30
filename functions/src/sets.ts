import { DocumentReference, Transaction } from "firebase-admin/firestore";
import { HttpsError } from "firebase-functions/v2/https";
import { key, hash, products, userId, uuid, fields, label } from "./catalog";

type Item = {
  id: string; productId: string; name: string; quantity: string|null; unit: string|null; note: string|null;
};
type Alias = { id: string; name: string };
type Template = { id: string; name: string; items: Item[]; aliases: Alias[] };
type State = {
  sets: Template[];
  retired: string[];
  redirects: Record<string,string>;
};
type Change = {
  kind: "import"|"create"|"patch"|"delete"|"finish"|"removeProduct";
  id: string;
  name?: string;
  items?: Partial<Item>[];
  removed?: string[];
  aliases?: Alias[];
  dropped?: string[];
  order?: string[];
};
type Request = {
  familyId: string; membershipId: string; clientId: string;
  sequence: number; operationId: string; change: Change;
};
type Result = { conflict?: string; catalogRevision?: number };

function invalid(): never {
  throw new HttpsError("invalid-argument", "Invalid set request");
}
function capacity(): never {
  throw new HttpsError("failed-precondition", "Family sets capacity reached");
}
function id(value: unknown) {
  if (typeof value !== "string" || !uuid.test(value)) invalid();
}
function array<T>(values: T[], check: (value:T)=>void) {
  if (!Array.isArray(values) || values.length > 1000) invalid();
  for (const value of values) check(value);
}

export function validateSets(data: Request) {
  const common = ["protocol", "familyId", "membershipId", "clientId"];
  if (typeof data.familyId !== "string" || !/^[a-zA-Z0-9]{20}$/.test(data.familyId)) invalid();
  id(data.clientId);
  id(data.membershipId);
  if (!data.change) {
    fields(data, common);
    return;
  }
  fields(data, [...common, "sequence", "operationId", "change"]);
  id(data.operationId);
  if (!Number.isSafeInteger(data.sequence) || data.sequence < 1) invalid();
  const c = data.change;
  if (c.kind === "finish") {
    fields(c, ["kind"]);
    return;
  }
  if (c.kind === "removeProduct") {
    fields(c, ["kind", "id"]);
    if (typeof c.id !== "string" || !userId.test(c.id)) invalid();
    return;
  }
  id(c.id);
  if (c.kind === "delete") {
    fields(c, ["kind", "id"]);
    return;
  }
  const patch = c.kind === "patch";
  if (!patch && c.kind !== "import" && c.kind !== "create") invalid();
  fields(c, ["kind", "id", "items", "aliases", "removed", "dropped"], patch ? ["name", "order"] : ["name"]);
  if (!patch || c.name !== undefined) label(c.name);
  if (!patch && (!c.items?.length || c.removed?.length || c.dropped?.length)) invalid();
  array(c.removed!, id);
  array(c.dropped!, id);
  if (c.order !== undefined) array(c.order, id);
  array(c.aliases!, a => {
    fields(a, ["id","name"]);
    id(a.id);
    label(a.name);
  });
  array(c.items!, item => {
    const keys = ["productId", "name", "quantity", "unit", "note"];
    const full = !patch || item.productId !== undefined;
    fields(item, full ? ["id", ...keys] : ["id"], full ? [] : keys.slice(1));
    id(item.id);
    if (full && (typeof item.productId !== "string" || !products.has(item.productId) && !userId.test(item.productId))) invalid();
    if (item.name !== undefined) label(item.name);
    if (item.quantity != null && (typeof item.quantity !== "string" ||
        !/^\d{1,32}([,.\/]\d{1,32})?$/.test(item.quantity) || /\/0+$/.test(item.quantity))) invalid();
    if (item.unit != null) label(item.unit);
    if (item.note != null && (typeof item.note !== "string" || item.note.length > 500 ||
        /[\p{Cc}\p{Cs}]/u.test(item.note))) invalid();
  });
}

// Compare exact rational amounts in base units, preserving multiplicity.
function signature(item: Item) {
  const unit = key(item.unit ?? "").replace(/\.$/, "");
  const group = ({кг:"г", л:"мл", гр:"г", штука:"шт", штук:"шт", упаковка:"уп"} as Record<string,string>)[unit] ?? unit;
  const [whole, fraction = ""] = (item.quantity ?? "0").split(/[,.\/]/);
  const ratio = item.quantity?.includes("/");
  const n = BigInt(ratio ? whole : whole + fraction) * (unit === "кг" || unit === "л" ? 1000n : 1n);
  const d = ratio ? BigInt(fraction) : 10n ** BigInt(fraction.length);
  let a = n, b = d;
  while (b) [a,b] = [b,a%b];
  return JSON.stringify([item.productId, group, item.quantity == null ? null : String(n/a)+"/"+String(d/a),
    key(item.note ?? "")]);
}

function matchItems(existing: Item[], incoming: Item[]) {
  if (existing.length !== incoming.length) return;
  const remaining = existing.map(item => ({ item, key: signature(item) }));
  const matches: Item[] = [];
  for (const item of incoming) {
    const value = signature(item);
    const index = remaining.findIndex(entry => entry.key === value);
    if (index < 0) return;
    matches.push(remaining.splice(index, 1)[0].item);
  }
  return matches;
}

async function apply(tx: Transaction, family: DocumentReference, state: State, c: Change,
                     operationId: string): Promise<Result> {
  const retired = new Set(state.retired);
  const resolve = (id: string) => state.redirects[id] ?? id;
  const target = resolve(c.id);
  let set = state.sets.find(s => s.id === target);
  if (c.kind === "delete") {
    if (set) {
      state.sets = state.sets.filter(s => s !== set);
      state.retired.push(target, ...set.items.map(i => i.id), ...set.aliases.map(a => a.id));
    } else if (!retired.has(target)) state.retired.push(target);
    return {};
  }
  if (retired.has(target) || (c.kind === "patch" && !set)) return { conflict: "deleted" };
  if (c.kind !== "patch" && set) return {};
  const records = family.collection("catalogRecords");
  const references = new Map<string,string>();
  for (const item of c.items!) {
    if (!item.productId || products.has(item.productId)) continue;
    if (!references.has(item.productId)) {
      const source = (await tx.get(records.doc("product-"+item.productId))).data();
      const product = source?.redirect ?? item.productId;
      const record = source?.redirect ? (await tx.get(records.doc("product-"+product))).data() : source;
      if (!record?.name || record.deleted) return { conflict: "unavailable" };
      references.set(item.productId, product);
    }
    item.productId = references.get(item.productId)!;
  }
  const owner = (name:string) => state.sets.find(s => key(s.name) === key(name));
  const result: Result = {};
  let replaced: string | undefined;
  if (!set) {
    const existing = owner(c.name!);
    const matches = existing && c.kind === "import" ? matchItems(existing.items, c.items as Item[]) : undefined;
    if (existing && matches) {
      set = existing;
      state.redirects[c.id] = set.id;
      c.items!.forEach((item, i) => {
        if (item.id !== matches[i].id) state.redirects[item.id!] = matches[i].id;
      });
    } else {
      let name = c.name!;
      if (existing) {
        result.conflict = c.kind === "import" ? "import" : "numbered";
        for (let n = 2; owner(name); n++) {
          const suffix = " ("+n+")";
          name = c.name!.slice(0,120-suffix.length).trimEnd()+suffix;
        }
      }
      set = { id: target, name, items: [], aliases: [] };
      state.sets.push(set);
      for (const item of c.items as Item[]) {
        if (retired.has(item.id) || state.sets.some(s => s.items.some(i => i.id === item.id))) continue;
        set.items.push(item);
      }
      if (!set.items.length) {
        state.sets.pop();
        return { conflict: "deleted" };
      }
    }
  } else {
    if (c.name !== undefined) {
      if (owner(c.name) && owner(c.name) !== set) result.conflict = "rename";
      else {
        if (key(set.name) !== key(c.name)) replaced = set.name;
        set.name = c.name;
      }
    }
    for (const id of c.removed!) {
      const item = set.items.find(i => i.id === resolve(id));
      if (item) {
        state.retired.push(item.id);
        set.items.splice(set.items.indexOf(item),1);
      }
    }
    for (const item of c.items!) {
      const id = resolve(item.id!);
      const current = set.items.find(i => i.id === id);
      if (current && !item.productId) Object.assign(current, {...item,id});
      else if (!current && item.productId && !retired.has(id) && !state.retired.includes(id) &&
               !state.sets.some(s => s.items.some(i => i.id === id))) {
        set.items.push({...item,id} as Item);
      } else if (!current) result.conflict = "deleted";
    }
    if (c.order) {
      const ordered = [...new Set(c.order.map(resolve))].map(id => set!.items.find(i => i.id === id))
        .filter((i): i is Item => !!i);
      const slots = new Set(ordered);
      set.items = set.items.map(item => slots.has(item) ? ordered.shift()! : item);
    }
  }
  for (const id of c.dropped!) {
    const alias = set.aliases.find(a => a.id === resolve(id));
    if (alias && !(result.conflict === "rename" && key(alias.name) === key(c.name!))) {
      state.retired.push(alias.id);
      set.aliases.splice(set.aliases.indexOf(alias),1);
    }
  }
  for (const alias of c.aliases!) {
    if (key(alias.name) === key(set.name)) continue;
    const existing = set.aliases.find(a => key(a.name) === key(alias.name));
    if (existing) {
      if (alias.id !== existing.id) state.redirects[alias.id] = existing.id;
    } else if (!retired.has(alias.id) && !state.retired.includes(alias.id) &&
               !state.sets.some(s => s.aliases.some(a => a.id === alias.id))) set.aliases.push(alias);
  }
  if (replaced) {
    const promoted = set.aliases.find(a => key(a.name) === key(set.name));
    if (promoted) {
      state.retired.push(promoted.id);
      set.aliases.splice(set.aliases.indexOf(promoted), 1);
    }
    // The same operation ID identifies the offline alias and the accepted one.
    if (!set.aliases.some(a => key(a.name) === key(replaced!))) {
      set.aliases.push({id: operationId, name: replaced});
    }
  }
  return result;
}

// A closed pilot must explicitly enumerate every installation. Account membership
// alone cannot prove that a second phone has imported its local templates.
async function deletionAllowed(tx: Transaction, family: DocumentReference) {
  const config = (await tx.get(family.collection("sync").doc("setAccess"))).data();
  if (!config || !Array.isArray(config.clients) || !config.clients.length || config.clients.length > 20) return false;
  const members = await tx.get(family.collection("members"));
  const devices = new Map<string,string>();
  for (const entry of config.clients) {
    if (!entry || !uuid.test(entry.clientId) || devices.has(entry.clientId) ||
        !members.docs.some(m => m.get("membershipId") === entry.membershipId)) return false;
    devices.set(entry.clientId, entry.membershipId);
  }
  if (members.docs.some(m => ![...devices.values()].includes(m.get("membershipId")))) return false;
  const familyDoc = await tx.get(family);
  if (familyDoc.get("memberCount") !== members.size) return false;
  for (const collection of ["clients", "catalogClients", "setClients"]) {
    const known = await tx.get(family.collection(collection).limit(21));
    if (known.docs.some(d => devices.get(d.id) !== d.get("membershipId"))) return false;
    if (collection === "setClients" && (known.size !== devices.size || known.docs.some(d => !d.get("complete"))))
      return false;
  }
  return true;
}

async function removeProduct(tx: Transaction, family: DocumentReference, state: State, id: string): Promise<Result> {
  const records = family.collection("catalogRecords");
  const ref = records.doc("product-"+id);
  const product = (await tx.get(ref)).data();
  if (!product?.name || product.deleted || product.redirect) return { conflict: "unavailable" };
  if (!await deletionAllowed(tx, family)) return { conflict: "devices" };
  const list = await tx.get(family.collection("sync").doc("list"));
  if (!list.get("snapshot") || list.get("legacyWriter")) return { conflict: "devices" };
  const rows = JSON.parse(list.get("snapshot")) as {productId:string|null; name:string}[];
  const sources = (await tx.get(records.where("redirect","==",id).limit(201))).docs;
  if (sources.length > 200) return { conflict: "devices" };
  const ids = new Set([id, ...sources.map(d => d.id.slice("product-".length))]);
  if (rows.some(row => row.productId ? ids.has(row.productId) : key(row.name) === key(product.name)))
    return { conflict: "purchases" };
  if (state.sets.some(s => s.items.some(i => ids.has(i.productId)))) return { conflict: "ingredients" };
  const catalog = family.collection("sync").doc("catalog");
  const revision = ((await tx.get(catalog)).get("catalogRevision") ?? 0) + 1;
  tx.set(ref, {deleted:true});
  tx.delete(records.doc("product-name-"+hash(key(product.name))));
  tx.delete(records.doc("preference-"+id));
  tx.set(catalog, {catalogRevision:revision});
  tx.create(family.collection("catalogPages").doc(String(revision)), {
    revision, events:[{kind:"delete",id}],
  });
  return { catalogRevision: revision };
}

export async function setsExchange(tx: Transaction, family: DocumentReference, uid: string,
                                   data: Request, digest: string) {
  const meta = family.collection("sync").doc("sets");
  const list = family.collection("sync").doc("list");
  const client = family.collection("setClients").doc(data.clientId);
  const [doc, checkpoint, existingList] = await tx.getAll(meta, client, list);
  const revision = doc.get("revision") ?? 0;
  const state: State = doc.exists ? JSON.parse(doc.get("snapshot")) : {sets:[], retired:[], redirects:{}};
  if (checkpoint.exists && (checkpoint.get("uid") !== uid || checkpoint.get("membershipId") !== data.membershipId))
    throw new HttpsError("permission-denied", "Client belongs to another membership");
  const response = {protocol:4, revision,
    ...(data.change?.kind === "import" ? {} : {sets: state.sets, redirects: state.redirects}),
    catalogRevision: existingList.get("catalogRevision") ?? 0};
  if (!data.change) return response;
  const previous = checkpoint.get("sequence") ?? 0;
  if (data.sequence === previous) {
    if (checkpoint.get("hash") !== digest) invalid();
    const result = checkpoint.get("result");
    return {...response, operationId:data.operationId, ...result,
      catalogRevision: Math.max(response.catalogRevision, result.catalogRevision ?? 0)};
  }
  if (data.sequence !== previous + 1) throw new HttpsError("out-of-range", "Outdated sets sequence");
  const complete = checkpoint.get("complete") === true;
  const change = data.change;
  if (complete ? ["import","finish"].includes(change.kind) : !["import","finish"].includes(change.kind)) invalid();
  const result = change.kind === "finish" ? {} : change.kind === "removeProduct"
    ? await removeProduct(tx, family, state, change.id) : await apply(tx, family, state, change, data.operationId);
  const snapshot = JSON.stringify(state);
  if (Buffer.byteLength(snapshot) > 900*1024 || state.sets.length > 1000 ||
      state.sets.some(s => s.items.length > 1000 || s.aliases.length > 1000)) capacity();
  const accepted = revision + 1;
  tx.set(meta, {revision:accepted, snapshot});
  if (existingList.exists) tx.update(list, {setRevision:accepted,
    ...(result.catalogRevision ? {catalogRevision:result.catalogRevision} : {})});
  tx.set(client, {uid, membershipId:data.membershipId, sequence:data.sequence, hash:digest,
    complete:complete || change.kind === "finish", result});
  return {...response, revision:accepted, operationId:data.operationId, ...result};
}
