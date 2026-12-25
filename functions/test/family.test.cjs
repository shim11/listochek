const { test, after } = require("node:test");
const assert = require("node:assert/strict");
const { randomUUID, createHash } = require("node:crypto");
const { initializeApp } = require("firebase-admin/app");
const { getFirestore } = require("firebase-admin/firestore");

const projectId = "demo-listochek";
const host = "127.0.0.1:8080";
assert.equal(process.env.FIRESTORE_EMULATOR_HOST, host);
assert.equal(process.env.FIREBASE_AUTH_EMULATOR_HOST, "127.0.0.1:9099");
const db = getFirestore(initializeApp({ projectId }));
after(() => db.terminate());

async function account() {
  const response = await fetch("http://127.0.0.1:9099/identitytoolkit.googleapis.com/v1/accounts:signUp?key=demo", {
    method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ returnSecureToken: true }),
  });
  const { localId: uid, idToken: token } = await response.json();
  assert.ok(uid && token);
  return { uid, token };
}

async function call(user, data, error, endpoint = "family") {
  const headers = { "Content-Type": "application/json" };
  if (user) headers.Authorization = "Bearer " + user.token;
  const response = await fetch("http://127.0.0.1:5001/demo-listochek/me-west1/" + endpoint, {
    method: "POST", headers, body: JSON.stringify({ data }),
  });
  const body = await response.json();
  if (error) return assert.equal(body.error?.status, error, JSON.stringify(body));
  assert.ok(response.ok, JSON.stringify(body));
  return body.result;
}

const create = { action: "create", epoch: "" };
const get = { action: "get" };
function change(family, user, action, extra = {}) {
  const { membershipId } = family.members.find(m => m.uid === user.uid);
  return { action, membershipId, revision: family.revision, ...extra };
}

async function seed(family, user) {
  const member = { uid: user.uid, name: "Борис", role: "member", membershipId: randomUUID() };
  const ref = db.doc("families/" + family.id);
  const batch = db.batch();
  batch.create(ref.collection("members").doc(user.uid), member);
  batch.create(db.doc("users/" + user.uid), { familyId: family.id, membershipId: member.membershipId });
  batch.update(ref, { memberCount: family.memberCount + 1, revision: family.revision + 1 });
  await batch.commit();
  return member.membershipId;
}

test("auth, UID, malformed input and direct Firestore access", async () => {
  await call(null, get, "UNAUTHENTICATED");
  const user = await account();
  for (const data of [{ ...get, uid: "other" }, { ...get, familyId: "other" },
    { ...create, epoch: "bad" }, { action: "profile", name: "x".repeat(3000) }]) {
    await call(user, data, "INVALID_ARGUMENT");
  }
  assert.deepEqual(await call(user, get), { family: null, epoch: "" });
  const { family } = await call(user, create);
  for (const method of ["GET", "DELETE", "PATCH"]) {
    const response = await fetch("http://" + host + "/v1/projects/" + projectId +
      "/databases/(default)/documents/families/" + family.id, {
      method, headers: { Authorization: "Bearer " + user.token, "Content-Type": "application/json" },
      body: method === "PATCH" ? "{}" : undefined,
    });
    assert.equal(response.status, 403, await response.text());
  }
});

test("concurrent creation, replay, closure and new epoch", async () => {
  const user = await account();
  const results = await Promise.all(Array.from({ length: 4 }, () => call(user, create)));
  const family = results[0].family;
  assert.equal(family.name, "Наша семья");
  assert.equal(family.ownerUid, user.uid);
  for (const result of results) assert.deepEqual(result.family, family);
  assert.equal((await db.collection("families").where("ownerUid", "==", user.uid).get()).size, 1);
  const rename = change(family, user, "rename", { name: " Дом " });
  const renamed = (await call(user, rename)).family;
  assert.equal(renamed.name, "Дом");
  assert.deepEqual(await call(user, rename), { family: renamed, stale: true });
  const close = change(renamed, user, "delete");
  const empty = await call(user, close);
  assert.equal(empty.family, null);
  assert.deepEqual(await call(user, get), empty);
  assert.equal((await call(user, close)).stale, true);
  assert.equal((await call(user, create)).stale, true);
  const next = await call(user, { ...create, epoch: empty.epoch });
  assert.notEqual(next.family.id, family.id);
  assert.equal((await call(user, rename)).stale, true);
});

test("role boundaries, own name, transfer race, removal and closure", async () => {
  const [owner, user, outsider] = await Promise.all([account(), account(), account()]);
  const initial = (await call(owner, create)).family;
  const target = await seed(initial, user);
  const family = (await call(user, get)).family;
  assert.equal(family.memberCount, 2);
  const other = (await call(outsider, create)).family;
  const rename = change(family, owner, "rename", { name: "Чужая" });
  assert.deepEqual(await call(outsider, rename), { family: other, stale: true });
  for (const action of ["delete", "rename", "remove", "transfer"]) {
    const extra = action === "delete" ? {} : action === "rename" ? { name: "Дом" } : { target };
    await call(user, change(family, user, action, extra), "PERMISSION_DENIED");
  }
  const profile = change(family, user, "profile", { name: "Боря" });
  await call(user, { ...profile, uid: owner.uid }, "INVALID_ARGUMENT");
  await call(user, { ...profile, name: " " }, "INVALID_ARGUMENT");
  const updated = (await call(user, profile)).family;
  assert.equal(updated.members.find(m => m.uid === user.uid).name, "Боря");
  assert.equal(updated.members.find(m => m.uid === owner.uid).name, initial.members[0].name);
  const transfer = change(updated, owner, "transfer", { target });
  const results = await Promise.all([call(owner, transfer), call(owner, transfer)]);
  assert.equal(results.filter(r => r.stale).length, 1);
  const transferred = (await call(user, get)).family;
  assert.equal(transferred.ownerUid, user.uid);
  assert.equal(transferred.members.filter(m => m.role === "owner").length, 1);
  await call(owner, change(transferred, owner, "delete"), "PERMISSION_DENIED");
  const old = change(transferred, owner, "profile", { name: "Старое" });
  const removed = await call(user, change(transferred, user, "remove", { target: old.membershipId }));
  assert.equal(removed.family.memberCount, 1);
  assert.equal((await call(owner, old)).stale, true);
  assert.equal((await call(owner, get)).family, null);
  await call(user, change(removed.family, user, "remove", { target }), "PERMISSION_DENIED");
  await call(user, change(removed.family, user, "delete"));
  assert.equal((await call(user, get)).family, null);
});

test("bounded deletion of ten members and rejection of an invalid roster", async () => {
  const owner = await account();
  let family = (await call(owner, create)).family;
  const users = [];
  for (let i = 0; i < 9; i++) {
    const user = await account();
    users.push(user);
    await seed(family, user);
    family = (await call(owner, get)).family;
  }
  assert.equal(family.memberCount, 10);
  const overflow = await account();
  await seed(family, overflow);
  await call(owner, get, "PERMISSION_DENIED");
  const invalid = db.doc("families/" + family.id);
  const repair = db.batch();
  repair.delete(invalid.collection("members").doc(overflow.uid));
  repair.delete(db.doc("users/" + overflow.uid));
  repair.update(invalid, { memberCount: 10, revision: family.revision + 2 });
  await repair.commit();
  family = (await call(owner, get)).family;
  await call(owner, change(family, owner, "delete"));
  for (const user of users) assert.equal((await call(user, get)).family, null);
  const ref = db.doc("families/" + family.id);
  assert.equal((await ref.get()).get("status"), "closed");
  assert.equal((await ref.collection("members").get()).size, 0);
  assert.equal((await call(users[0], change(family, users[0], "profile", { name: "Имя" }))).stale, true);
});

test("account rate limit", async () => {
  const user = await account();
  for (let i = 0; i < 12; i++) await call(user, create);
  await call(user, create, "RESOURCE_EXHAUSTED");
  assert.ok((await call(user, get)).family);
});

test("get quota covers empty accounts and families, independently of mutations", async () => {
  const user = await account();
  for (let i = 0; i < 59; i++) assert.equal((await call(user, get)).family, null);
  const family = (await call(user, create)).family;
  const results = await Promise.allSettled([call(user, get), call(user, get)]);
  assert.equal(results.filter(result => result.status === "fulfilled").length, 1);
  assert.deepEqual(results.find(result => result.status === "fulfilled").value.family, family);
  await call(user, get, "RESOURCE_EXHAUSTED");
  assert.ok((await call(user, create)).family);
  assert.equal((await call(await account(), get)).family, null);

  const ref = db.doc("users/" + user.uid);
  const timestamps = (await ref.get()).get("getAttempts");
  assert.equal(timestamps.length, 60);
  timestamps[0] = Date.now() - 60_000;
  await ref.update({ getAttempts: timestamps });
  assert.deepEqual((await call(user, get)).family, family);
  await call(user, get, "RESOURCE_EXHAUSTED");
});

test("forbidden mutations consume the account quota", async () => {
  const owner = await account();
  const member = await account();
  await seed((await call(owner, create)).family, member);
  const family = (await call(member, get)).family;
  const close = change(family, member, "delete");
  for (let i = 0; i < 12; i++) await call(member, close, "PERMISSION_DENIED");
  await call(member, close, "RESOURCE_EXHAUSTED");
  assert.deepEqual((await call(owner, get)).family, family);
});

const preview = token => ({ action: "preview", token });
const accept = (token, details, epoch = "") => ({ action: "accept", token, epoch, ...details });
const invite = (user, family) => call(user, change(family, user, "invite"));
const revoke = (user, family, member) => change(family, user, "revoke", {
  target: member.membershipId, inviteId: member.invitation,
});
const inviteRef = token => db.doc("invitations/" + createHash("sha256").update(token).digest("hex"));

test("concurrent issuance, minimal preview, expiry and renewal", async () => {
  const owner = await account();
  const guest = await account();
  const { family } = await call(owner, create);
  const issued = await Promise.all([invite(owner, family), invite(owner, family)]);
  const { token, remainingMs } = issued[0].invitation;
  assert.match(token, /^[a-f0-9]{64}$/);
  assert.equal(issued[1].invitation.token, token);
  assert.ok(remainingMs > 0 && remainingMs <= 86400000);
  const ref = inviteRef(token);
  const doc = await ref.get();
  assert.equal(doc.get("expiresAt") - doc.get("createdAt"), 86400000);
  const direct = await fetch("http://" + host + "/v1/projects/" + projectId +
    "/databases/(default)/documents/" + ref.path, { headers: { Authorization: "Bearer " + owner.token } });
  assert.equal(direct.status, 403);
  const details = { name: family.name, inviter: family.members[0].name, memberCount: 1 };
  assert.deepEqual(await call(guest, preview(token)), { preview: details });
  const member = db.doc("families/" + family.id + "/members/" + owner.uid);
  const batch = db.batch();
  batch.update(ref, { expiresAt: Date.now() - 1 });
  batch.update(member, { "invitation.expiresAt": Date.now() - 1 });
  await batch.commit();
  assert.equal((await call(guest, preview(token))).issue, "expired");
  assert.equal((await call(guest, accept(token, details))).issue, "expired");
  const next = await invite(owner, family);
  assert.notEqual(next.invitation.token, token);
  assert.equal((await call(owner, revoke(owner, issued[0].family, issued[0].family.members[0]))).stale, true);
  assert.equal((await call(guest, preview(next.invitation.token))).preview.name, family.name);
});

test("member invitations, authorization, revoke, transfer, removal and closure", async () => {
  const [owner, member, other, guest] = await Promise.all(Array.from({ length: 4 }, account));
  let { family } = await call(owner, create);
  const target = await seed(family, member);
  family = (await call(owner, get)).family;
  await seed(family, other);
  family = (await call(owner, get)).family;
  const first = await invite(member, family);
  const mine = first.family.members.find(m => m.uid === member.uid);
  const ownerView = (await call(owner, get)).family;
  assert.equal(ownerView.members.find(m => m.uid === member.uid).invitation, mine.invitation);
  assert.equal((await call(other, get)).family.members.find(m => m.uid === member.uid).invitation, undefined);
  await call(other, revoke(other, family, mine), "PERMISSION_DENIED");
  assert.equal((await call(guest, revoke(owner, family, mine))).stale, true);
  await call(member, revoke(member, family, mine));
  assert.equal((await call(guest, preview(first.invitation.token))).issue, "invalid");
  const second = await invite(member, family);
  await call(owner, revoke(owner, family, second.family.members.find(m => m.uid === member.uid)));
  assert.equal((await call(guest, preview(second.invitation.token))).issue, "invalid");
  const third = await invite(member, family);
  const own = await invite(owner, family);
  family = (await call(owner, change(family, owner, "transfer", { target }))).family;
  assert.ok((await call(guest, preview(third.invitation.token))).preview);
  assert.ok((await call(guest, preview(own.invitation.token))).preview);
  await call(owner, revoke(owner, family, third.family.members.find(m => m.uid === member.uid)), "PERMISSION_DENIED");
  family = (await call(member, change(family, member, "remove", { target: own.family.members.find(m => m.uid === owner.uid).membershipId }))).family;
  assert.equal((await call(guest, preview(own.invitation.token))).issue, "invalid");
  await call(member, change(family, member, "delete"));
  assert.equal((await call(guest, preview(third.invitation.token))).issue, "invalid");
});

test("one winner, replay after lost response, epoch and existing membership", async () => {
  const [owner, a, b, existing] = await Promise.all(Array.from({ length: 4 }, account));
  const { family } = await call(owner, create);
  const { invitation: { token } } = await invite(owner, family);
  const { preview: details } = await call(a, preview(token));
  const request = accept(token, details);
  const other = await call(existing, create);
  assert.equal((await call(existing, request)).issue, "alreadyMember");
  assert.deepEqual(await call(existing, get), other);
  assert.equal((await call(a, { ...request, epoch: randomUUID() })).issue, "changed");
  assert.equal((await call(a, { ...request, memberCount: 2 })).issue, "changed");
  const results = await Promise.all([call(a, request), call(b, request)]);
  assert.equal(results.filter(r => r.joined).length, 1);
  assert.equal(results.filter(r => r.issue === "used").length, 1);
  const winner = results[0].joined ? a : b;
  assert.equal((await call(winner, request)).joined, true);
  assert.deepEqual(await call(winner, preview(token)), { joined: true });
  const roster = (await call(owner, get)).family;
  assert.equal(roster.revision, 2);
  assert.equal(roster.memberCount, 2);
  assert.equal((await inviteRef(token).get()).get("token"), undefined);
  assert.notEqual((await invite(owner, roster)).invitation.token, token);
  await call(owner, change(roster, owner, "remove", { target: roster.members.find(m => m.uid === winner.uid).membershipId }));
  assert.equal((await call(winner, request)).joined, true);
  assert.equal((await call(winner, get)).family, null);
});

test("0.8.2 payloads and stale operations with active invitations", async () => {
  const owner = await account();
  const guest = await account();
  const { family } = await call(owner, create);
  const issued = await invite(owner, family);
  const token = issued.invitation.token;
  const oldPreview = (await call(guest, preview(token))).preview;
  const renamed = await call(owner, change(family, owner, "rename", { name: "Дом" }));
  assert.equal(renamed.family.name, "Дом");
  assert.equal((await call(owner, revoke(owner, issued.family, issued.family.members[0]))).stale, true);
  assert.equal((await call(owner, change(family, owner, "invite"))).stale, true);
  assert.equal((await call(guest, accept(token, oldPreview))).issue, "changed");
  const details = (await call(guest, preview(token))).preview;
  const joined = await call(guest, accept(token, details));
  assert.equal(joined.family.revision, 3);
  const legacy = (await call(owner, get)).family;
  assert.equal(legacy.members.length, 2);
  assert.equal(legacy.members.find(m => m.uid === guest.uid).role, "member");
  const repeated = (await call(guest, create)).family;
  const byUid = (a, b) => a.uid.localeCompare(b.uid);
  assert.deepEqual(repeated.members.sort(byUid), joined.family.members.sort(byUid));
  assert.equal(repeated.id, joined.family.id);
  assert.equal(repeated.revision, joined.family.revision);
  assert.equal((await call(guest, preview(token))).joined, true);
});

test("last place and full family", async () => {
  const owner = await account();
  let { family } = await call(owner, create);
  const member = await account();
  await seed(family, member);
  for (let i = 0; i < 7; i++) {
    family = (await call(owner, get)).family;
    await seed(family, await account());
  }
  family = (await call(owner, get)).family;
  const users = [owner, member];
  const guests = await Promise.all([account(), account()]);
  const tokens = await Promise.all(users.map(async user => (await invite(user, family)).invitation.token));
  const previews = await Promise.all(tokens.map((token, i) => call(guests[i], preview(token))));
  const results = await Promise.all(tokens.map((token, i) =>
    call(guests[i], accept(token, previews[i].preview))));
  assert.equal(results.filter(r => r.joined).length, 1);
  assert.equal(results.filter(r => r.issue === "full").length, 1);
  family = (await call(owner, get)).family;
  assert.equal(family.memberCount, 10);
  assert.equal((await invite(owner, family)).issue, "full");
});

test("auth, malformed tokens, guessing and shared quotas", async () => {
  const user = await account();
  const token = "a".repeat(64);
  for (const action of ["invite", "revoke", "preview", "accept"]) {
    await call(null, { action }, "UNAUTHENTICATED");
  }
  for (const bad of ["", "../test", "A".repeat(64), null, 123]) {
    await call(user, preview(bad), "INVALID_ARGUMENT");
  }
  for (let i = 0; i < 55; i++) assert.equal((await call(user, preview(token))).issue, "invalid");
  await call(user, get, "RESOURCE_EXHAUSTED");
  const request = accept(token, { name: "Дом", inviter: "Анна", memberCount: 1 });
  for (let i = 0; i < 12; i++) assert.equal((await call(user, request)).issue, "invalid");
  await call(user, create, "RESOURCE_EXHAUSTED");
});
function item(name, values = {}) {
  return {id: randomUUID(), name, key: "name:"+name.toLowerCase(), productId:null, categoryId:"other",
    categoryName:"Другое", setId:null, setName:null, ingredientId:null, purchased:false,
    order:0, quantity:null, unit:null, note:null, ...values};
}
function operation(type, data) {
  return {type, base:0, operationId:randomUUID(), ...data};
}
async function setupSync() {
  const [owner, guest] = await Promise.all([account(), account()]);
  const {family} = await call(owner, create);
  const guestId = await seed(family, guest);
  const request = (user, membershipId) => (operations, error, extra) => call(user,
    {protocol:1, familyId:family.id, membershipId, operations, ...extra}, error, "familySync");
  return {owner, guest, family, send:request(owner, family.members[0].membershipId), join:request(guest, guestId)};
}

test("sync: competing imports, lost reply, empty list and independent rows", async () => {
  const {send, join, family} = await setupSync();
  const milk = item("Молоко", {quantity:"2", unit:"л", purchased:true});
  const potato = item("Картофель", {productId:"b0001",key:"builtin:b0001", quantity:"1", unit:"кг"});
  const a = operation("import", {items:[milk, potato]});
  const b = operation("import", {items:[
    item("Молоко", {quantity:"1000",unit:"мл",note:"свежее"}),
    item("Картошка", {productId:"b0001",key:"builtin:b0001",quantity:"3000",unit:"г"}),
    item("Яйца", {quantity:"10", unit:"шт."}), item("Яйца",{quantity:"1",unit:"уп."}),
    item("Молоко", {note:"кислое"}), item("Молоко 2%", {order:1}),
    item("Молоко",{setId:"a",ingredientId:"1"}), item("Молоко",{setId:"a",ingredientId:"2"}),
  ]});
  await Promise.all([send([a]), join([b])]);
  const result = await send([a]);
  assert.equal(result.revision, 2);
  assert.deepEqual((await join([b])).items,result.items);
  assert.deepEqual(await send([a]),result);
  assert.equal(result.items.length,8);
  const merged = result.items.find(row => row.note === "свежее");
  assert.ok(["2","2000"].includes(merged.quantity));
  assert.equal(merged.purchased,false);
  assert.equal(result.items.find(row => row.key === "builtin:b0001").quantity,"3000");
  assert.ok(result.items.every(row => !row.eventId));
  const clear = result.items.map(({id}) => operation("delete",{id}));
  assert.equal((await send(clear)).items.length,0);
  assert.equal((await join([b])).items.length,0);
  assert.equal((await db.doc("families/"+family.id+"/sync/list").get()).get("initialized"),true);
});

test("sync: atomic patches, duplicate events, stale edits and explicit re-add", async () => {
  const {send,join} = await setupSync();
  const empty = operation("import",{items:[]});
  assert.equal((await join([empty])).revision,1);
  const row = item("Чай");
  const add = operation("add",{items:[row]});
  const patch = fields => operation("patch",{id:row.id,fields});
  await send([add]);
  await Promise.all([join([patch({quantity:"2"})]),send([patch({purchased:true})])]);
  const bought = (await send([patch({order:10})])).items[0];
  assert.equal(bought.quantity,"2");
  assert.ok(bought.eventId);
  assert.equal((await join([patch({purchased:true})])).items[0].eventId,bought.eventId);
  const latest = await send([patch({quantity:"1"}),patch({quantity:"3",purchased:false})]);
  assert.equal(latest.items[0].quantity,"3");
  assert.equal(latest.items[0].eventId,null);
  assert.equal(latest.items[0].order,10);
  const remove = operation("delete",{id:row.id});
  await send([remove]);
  assert.equal((await join([patch({note:"старое"})])).items.length,0);
  assert.equal((await send([add])).items.length,0);
  assert.equal((await send([operation("add",{items:[row]})])).items.length,0);
  assert.equal((await join([operation("add",{items:[item("Чай")]})])).items.length,1);
});

test("sync: order, competing additions, missing amounts and incompatible notes", async () => {
  const {send,join} = await setupSync();
  const initial = operation("import",{items:[item("Хлеб",{order:4}),item("Сыр",{order:6})]});
  await send([initial]);
  const extra = operation("import",{items:[item("Мука",{order:2}),item("Чай",{order:1})]});
  assert.deepEqual((await join([extra])).items.map(x=>x.name),["Чай","Мука","Хлеб","Сыр"]);
  const add = (name, fields) => operation("add",{items:[item(name,fields)]});
  await Promise.all([send([add("Мука",{quantity:"1/3",unit:"кг"})]), join([add("Мука",{quantity:"500",unit:"г"})])]);
  const result = await send([add("Мука",{unit:"г"}),add("Мука",{quantity:"5"}),
    add("Чай",{note:"зелёный"}),add("Чай",{note:"чёрный"})]);
  assert.equal(result.items.length,6);
  assert.equal(result.items.find(x=>x.name==="Мука" && x.unit).quantity,"500");
  assert.equal(result.items.filter(x=>x.name==="Чай").length,2);
});

test("sync: capacity rolls back the batch and preserves replay protection", async () => {
  const {family,send} = await setupSync();
  const row = item("Чай");
  const imported = operation("import",{items:[row]});
  await send([imported]);
  const state = db.doc("families/"+family.id+"/sync/list");
  await state.update({receipts:1023});
  const first = operation("patch",{id:row.id,fields:{quantity:"3"}});
  const remove = operation("delete",{id:row.id});
  await send([first,remove],"FAILED_PRECONDITION");
  assert.equal((await send([imported])).items[0].quantity,null);
  await send([first]);
  await send([remove],"FAILED_PRECONDITION");
  assert.equal((await send([first])).items[0].quantity,"3");
  await state.update({receipts:2,retired:512});
  await send([remove],"FAILED_PRECONDITION");
  assert.equal((await send([imported])).items.length,1);
});

test("sync: membership, validation, quotas and Firestore boundaries", async () => {
  const {send, join, owner, guest, family} = await setupSync();
  const op = operation("import",{items:[item("Чай")]});
  await call(null,{},"UNAUTHENTICATED","familySync");
  await send([op],"INVALID_ARGUMENT",{uid:guest.uid});
  await send([op],"PERMISSION_DENIED",{membershipId:randomUUID()});
  await send([op],"PERMISSION_DENIED",{familyId:"z".repeat(20)});
  await send([op,op],"INVALID_ARGUMENT");
  await send([operation("import",{items:Array.from({length:201},()=>item("Чай"))})],"INVALID_ARGUMENT");
  await send([operation("import",{items:[item("Чай",{quantity:"-1"})]})],"INVALID_ARGUMENT");
  await send([op]);
  await send([{...op,items:[]}],"INVALID_ARGUMENT");
  const path = "families/"+family.id;
  const read = async (user, suffix, status, method = "GET", data) => {
    const response = await fetch("http://"+host+"/v1/projects/"+projectId+"/databases/(default)/documents"+suffix,{
      method, headers:{Authorization:"Bearer "+user.token,"Content-Type":"application/json"}, body:data && JSON.stringify(data),
    });
    assert.equal(response.status,status,await response.text());
  };
  await read(guest,"/"+path+"/items",200);
  await read(guest,"/"+path+"/sync/list",200);
  await read(owner,"/"+path+"/items/"+op.items[0].id,403,"PATCH",{fields:{}});
  for (const secret of ["receipts","retired","members"]) await read(owner,"/"+path+"/"+secret,403);
  await read(owner,"/invitations",403);
  await read(owner,"/syncQuotas",403);
  await read(owner,":runQuery",403,"POST",{structuredQuery:{from:[{collectionId:"items",allDescendants:true}]}});
  const outsider = await account();
  await read(outsider,"/"+path+"/items",403);
  const current = (await call(owner,get)).family;
  await call(owner,change(current,owner,"remove",{target:current.members.find(m=>m.uid===guest.uid).membershipId}));
  await join([op],"PERMISSION_DENIED");
  await read(guest,"/"+path+"/items",403);
  await db.doc("syncQuotas/"+owner.uid).set({attempts:Array(30).fill(Date.now())});
  await send([op],"RESOURCE_EXHAUSTED");
});
