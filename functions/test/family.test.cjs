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
  if (error) {
    assert.equal(body.error?.status, error, JSON.stringify(body));
    return body.error.details;
  }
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
test("cloud pilot: Google membership, revocation, bounded reads and denied writes",
  {skip: process.env.LISTOCHEK_TEST_PILOT !== "true"}, async () => {
  async function google() {
    const id_token = JSON.stringify({sub: randomUUID(), email: randomUUID()+"@example.org", email_verified:true});
    const response = await fetch("http://127.0.0.1:9099/identitytoolkit.googleapis.com/v1/accounts:signInWithIdp?key=demo", {
      method:"POST", headers:{"Content-Type":"application/json"},
      body:JSON.stringify({requestUri:"http://localhost", returnSecureToken:true,
        postBody:new URLSearchParams({providerId:"google.com", id_token}).toString()}),
    });
    const {localId:uid, idToken:token} = await response.json();
    assert.ok(uid && token);
    return {uid, token};
  }
  const [owner, guest, outsider] = await Promise.all([google(),google(),google()]);
  const {family} = await call(owner,create);
  const guestId = await seed(family,guest);
  const ownerId = family.members[0].membershipId;
  const gate = db.doc("syncAccess/pilot");
  const path = "/families/"+family.id;
  const list = path+"/sync/list";
  const events = path+"/events";
  const own = path+"/members/"+guest.uid;
  const payload = {protocol:2, familyId:family.id, membershipId:guestId, clientId:randomUUID(),
    sequence:1, operations:[operation("import",{items:[]})]};
  const send = (user, error, changes={}) => call(user,{...payload,...changes},error,"familySync");
  const catalog = (user, error, membershipId = guestId) => call(user, {
    protocol:3, familyId:family.id, membershipId, clientId:payload.clientId, after:0,
  }, error, "familySync");
  async function read(user, suffix, status, method="GET", body) {
    const response = await fetch("http://"+host+"/v1/projects/"+projectId+"/databases/(default)/documents"+suffix,{
      method, headers:{...(user ? {Authorization:"Bearer "+user.token} : {}),"Content-Type":"application/json"},
      body:body && JSON.stringify(body),
    });
    assert.equal(response.status,status,suffix);
  }
  await send(guest,"PERMISSION_DENIED");
  await catalog(guest,"PERMISSION_DENIED");
  await read(guest,list,403);
  await gate.create({familyId:family.id, members:{[owner.uid]:ownerId,[guest.uid]:guestId}});
  await send(outsider,"PERMISSION_DENIED");
  await send(guest,"PERMISSION_DENIED",{membershipId:randomUUID()});
  await send(guest,"PERMISSION_DENIED",{familyId:"x".repeat(20)});
  await send(guest,"PERMISSION_DENIED",{protocol:1,clientId:undefined,sequence:undefined});
  assert.equal((await db.collection("syncQuotas").get()).size,0);
  const initial = await send(guest);
  assert.equal((await catalog(guest)).protocol,3);
  await catalog(outsider,"PERMISSION_DENIED");
  await catalog(guest,"PERMISSION_DENIED",randomUUID());
  assert.deepEqual(await send(guest),initial);
  await send(owner,undefined,{membershipId:ownerId,clientId:randomUUID(),operations:[operation("import",{items:[]})]});
  await read(guest,list,200);
  await read(guest,own,200);
  await read(guest,path+"/members/"+owner.uid,403);
  await read(guest,events+"?pageSize=101",403);
  const query = limit => ({structuredQuery:{from:[{collectionId:"events"}],limit,
    orderBy:[{field:{fieldPath:"revision"},direction:"ASCENDING"}]}});
  await read(guest,path+":runQuery",200,"POST",query(100));
  await read(guest,path+":runQuery",403,"POST",query(101));
  for (const suffix of ["/syncAccess/pilot",path+"/items",path+"/clients",path+"/retired",path+"/receipts",path+"/members"])
    await read(guest,suffix,403);
  await read(guest,list,403,"PATCH",{fields:{}});
  await read(guest,own,403,"DELETE");
  await read(guest,events+"/test",403,"PATCH",{fields:{}});
  await read(null,list,403);
  await read(outsider,list,403);
  const anonymous = await account();
  const otherId = await seed((await call(owner,get)).family,anonymous);
  await gate.update({["members."+anonymous.uid]:otherId});
  await send(anonymous,"PERMISSION_DENIED",{membershipId:otherId});
  await catalog(anonymous,"PERMISSION_DENIED",otherId);
  await read(anonymous,list,403);
  const current = (await call(owner,get)).family;
  await call(owner,change(current,owner,"remove",{target:guestId}));
  await read(guest,list,403);
  await send(guest,"PERMISSION_DENIED");
  const ticket = (await invite(owner,(await call(owner,get)).family)).invitation.token;
  const details = (await call(guest,preview(ticket))).preview;
  const epoch = (await call(guest,get)).epoch;
  const rejoined = (await call(guest,accept(ticket,details,epoch))).family;
  const newId = rejoined.members.find(m=>m.uid===guest.uid).membershipId;
  assert.notEqual(newId,guestId);
  await send(guest,"PERMISSION_DENIED",{membershipId:newId});
  await read(guest,list,403);
  await gate.delete();
  await read(owner,list,403);
  await catalog(owner,"PERMISSION_DENIED",ownerId);
  await send(owner,"PERMISSION_DENIED",{membershipId:ownerId});
});


async function setupSets() {
  const {owner, guest, family} = await setupSync();
  const ref = db.doc("families/"+family.id);
  const client = async user => {
    const membershipId = (await db.doc("users/"+user.uid).get()).get("membershipId");
    const base = {familyId: family.id, membershipId, clientId: randomUUID()};
    const callSync = (data, error) => call(user, {...base,...data}, error, "familySync");
    let sequence = 0;
    const packet = change => ({protocol:4, sequence:++sequence, operationId:randomUUID(), change});
    return {
      base, callSync, packet, write: change => callSync(packet(change)),
      read: () => callSync({protocol:4}),
      list: (sequence, op) => callSync({protocol:2,sequence,operations:[op]}),
      catalog: (sequence, changes) => callSync({protocol:3,sequence,operationId:randomUUID(),initial:false,changes}),
    };
  };
  const [a,b] = await Promise.all([client(owner),client(guest)]);
  await a.list(1,operation("import",{items:[]}));
  return {a,b,ref};
}
const ingredient = (productId = "b0001", fields = {}) =>
  ({id:randomUUID(), productId, name:"Молоко", quantity:null, unit:null, note:null, ...fields});
const template = (name, items, aliases = []) =>
  ({kind:"import", id:randomUUID(), name, items, aliases:aliases.map(name=>({id:randomUUID(),name})),removed:[],dropped:[]});
const patchSet = (id, fields) => ({kind:"patch",id,items:[],aliases:[],removed:[],dropped:[],...fields});

test("sets: import, rational measures, concurrent naming, retries and isolated revisions", async () => {
  const {a,b,ref} = await setupSets();
  const first = template("Жужка", [ingredient("b0001",{quantity:"1",unit:"л"}),ingredient("b0002")],["Суп"]);
  const same = template("  ЖУЖКА ", [ingredient("b0002"),ingredient("b0001",{quantity:"1000",unit:"мл"})],["СУП","Обед"]);
  await a.write(first);
  const request = b.packet(same);
  await b.callSync(request);
  assert.equal((await b.callSync(request)).revision,2);
  await b.callSync({...request,operationId:randomUUID()},"INVALID_ARGUMENT");
  const merged = (await a.read()).sets[0];
  assert.deepEqual(merged.items, first.items);
  assert.deepEqual(merged.aliases.map(a=>a.name),["Суп","Обед"]);
  const changes = await Promise.all([a,b].map((c,i)=>c.write(template("Жужка",[ingredient("b0001",{note:String(i)})]))));
  assert.ok(changes.every(reply=>reply.conflict==="import"));
  const state = await a.read();
  assert.deepEqual(state.sets.map(s=>s.name),["Жужка","Жужка (2)","Жужка (3)"]);
  assert.equal(state.revision,4);
  const list = (await ref.collection("sync").doc("list").get()).data();
  assert.equal(list.revision,1);
  assert.equal(list.setRevision,4);
  assert.deepEqual(JSON.parse(list.snapshot),[]);
  await a.callSync({protocol:4,membershipId:b.base.membershipId},"PERMISSION_DENIED");
  await a.callSync({protocol:4,clientId:b.base.clientId},"PERMISSION_DENIED");
});

test("sets: accepted renames retain actual names across concurrent edits and retries", async () => {
  const {a,b} = await setupSets();
  const first = template("Суп", [ingredient(), ingredient("b0002")], ["Обед"]);
  await a.write(first);
  await b.write(template("Ужин", [ingredient()], ["Суп"]));
  await Promise.all([a,b].map(client => client.write({kind:"finish"})));
  const rename = name => patchSet(first.id, {name});
  const request = a.packet(rename("Солянка"));
  await a.callSync(request);
  await b.write(rename("Рассольник"));
  const replay = await a.callSync(request);
  assert.equal(replay.sets[0].name, "Рассольник");
  assert.deepEqual(replay.sets[0].aliases.map(x=>x.name), ["Обед","Суп","Солянка"]);
  assert.equal(replay.sets[0].aliases[1].id, request.operationId);
  assert.equal((await a.write(rename(" УЖИН "))).conflict, "rename");
  await a.write(rename("  РАССОЛЬНИК "));
  const promoted = (await a.write(rename("обед"))).sets[0];
  assert.deepEqual(promoted.aliases.map(x=>x.name), ["Суп","Солянка","  РАССОЛЬНИК "]);
  assert.deepEqual(promoted.items, first.items);
  assert.equal(promoted.id, first.id);
  await Promise.all([a.write(rename("Борщ")), b.write(rename("Щи"))]);
  const final = (await b.read()).sets[0];
  assert.deepEqual([final.name,...final.aliases.map(x=>x.name)].sort(),
    ["Борщ","Щи","обед","Суп","Солянка","  РАССОЛЬНИК "].sort());
});

test("sets: field patches, shared aliases, order, duplicate requirements and deletion wins", async () => {
  const {a,b} = await setupSets();
  const one = ingredient(), two = ingredient("b0002");
  const first = template("Завтрак",[one,two],["Утро"]);
  await a.write(first);
  await a.write({kind:"finish"});
  await b.write({kind:"finish"});
  const add = ingredient(), other = ingredient();
  const edit = fields => patchSet(first.id,fields);
  await Promise.all([
    a.write(edit({items:[{id:one.id,quantity:"2"},add]})),
    b.write(edit({items:[{id:one.id,note:"жирное"},other]})),
  ]);
  const updated = (await a.read()).sets[0];
  assert.equal(updated.items[0].quantity,"2");
  assert.equal(updated.items[0].note,"жирное");
  assert.equal(updated.items.length,4);
  await b.write(edit({order:[two.id,one.id],items:[{id:one.id,quantity:"3"}]}));
  const reordered = (await a.read()).sets[0].items;
  assert.deepEqual(reordered.slice(0,2).map(i=>i.id),[two.id,one.id]);
  assert.equal(reordered[1].quantity,"3");
  const next = {...template("Ужин",[ingredient()]),kind:"create"};
  await b.write(next);
  const rename = await a.write(edit({name:"Ужин",dropped:[first.aliases[0].id],aliases:[{id:randomUUID(),name:"Вечер"}]}));
  assert.equal(rename.conflict,"rename");
  assert.equal(rename.sets[0].name,"Завтрак");
  assert.equal(rename.sets[0].aliases[0].name,"Вечер");
  await b.write(edit({removed:[one.id]}));
  assert.equal((await a.write(edit({items:[{id:one.id,note:"поздно"}]}))).conflict,"deleted");
  await a.write({kind:"delete",id:first.id});
  assert.equal((await b.write(edit({name:"Вернуть"}))).conflict,"deleted");
  assert.deepEqual((await b.read()).sets.map(s=>s.name),["Ужин"]);
});

test("sets: product deletion requires all devices and fences stale catalog, list and set references", async () => {
  const {a,b,ref} = await setupSets();
  const id = "user:"+randomUUID();
  const product = {kind:"product",id,name:"Тыква"};
  const category = {kind:"category",id:"user:"+randomUUID(),name:"Ферма"};
  await a.catalog(1,[product,category,{kind:"preference",id,category:category.id},{kind:"alias",id,name:"Овощ",remove:false}]);
  await a.write({kind:"finish"});
  const remove = {kind:"removeProduct",id};
  assert.equal((await a.write(remove)).conflict,"devices");
  const access = ref.collection("sync").doc("setAccess");
  await access.set({clients:[a.base,b.base]});
  assert.equal((await a.write(remove)).conflict,"devices");
  await b.write({kind:"finish"});
  const set = {...template("Обед",[ingredient(id)]),kind:"create"};
  await b.write(set);
  assert.equal((await a.write(remove)).conflict,"ingredients");
  await b.write({kind:"delete",id:set.id});
  const row = item("Тыква",{productId:id});
  await a.list(2,operation("add",{items:[row]}));
  assert.equal((await b.write(remove)).conflict,"purchases");
  await a.list(3,operation("patch",{id:row.id,fields:{purchased:true}}));
  assert.equal((await b.write(remove)).conflict,"purchases");
  await a.list(4,operation("delete",{id:row.id}));
  const request = b.packet(remove);
  const reply = await b.callSync(request);
  assert.equal(reply.conflict,undefined);
  assert.equal((await b.callSync(request)).catalogRevision,reply.catalogRevision);
  const records = ref.collection("catalogRecords");
  assert.equal((await records.doc("product-"+id).get()).get("deleted"),true);
  assert.equal((await records.doc("preference-"+id).get()).exists,false);
  assert.equal((await records.doc("category-"+category.id).get()).exists,true);
  assert.equal((await ref.collection("events").get()).size,1);
  await a.catalog(2,[product]);
  assert.equal((await records.doc("product-"+id).get()).get("deleted"),true);
  assert.equal((await a.write({...set,id:randomUUID()})).conflict,"unavailable");
  const old = await a.list(5,operation("add",{items:[item("Тыква",{productId:id})]}));
  assert.equal(old.items.length,0);
  assert.equal(old.acknowledgements[0].ignored.length,1);
  await a.callSync(a.packet({kind:"removeProduct",id:"b0001"}),"INVALID_ARGUMENT");
});

test("sets: concurrent purchase and deletion cannot leave a dangling product", async () => {
  const {a,b,ref} = await setupSets();
  await Promise.all([a,b].map(c=>c.write({kind:"finish"})));
  const id = "user:"+randomUUID();
  await a.catalog(1,[{kind:"product",id,name:"Тыква"}]);
  await ref.collection("sync").doc("setAccess").set({clients:[a.base,b.base]});
  const row = item("Тыква",{productId:id});
  const [removed,added] = await Promise.all([
    b.write({kind:"removeProduct",id}),
    a.list(2,operation("add",{items:[row]})),
  ]);
  assert.ok(removed.conflict === "purchases" && added.items.length === 1 ||
    !removed.conflict && added.items.length === 0);
  const record = await ref.collection("catalogRecords").doc("product-"+id).get();
  assert.equal(record.get("deleted") === true, added.items.length === 0);
});

test("sets: races with new references and unregistered legacy clients", async () => {
  const {a,b,ref} = await setupSets();
  await Promise.all([a,b].map(c=>c.write({kind:"finish"})));
  const id = "user:"+randomUUID();
  await a.catalog(1,[{kind:"product",id,name:"Тыква"}]);
  const access = ref.collection("sync").doc("setAccess");
  await access.set({clients:[a.base,b.base]});
  const [removed,added] = await Promise.all([
    a.write({kind:"removeProduct",id}),
    b.write({...template("Обед",[ingredient(id)]),kind:"create"}),
  ]);
  assert.ok(removed.conflict === "ingredients" && !added.conflict ||
    !removed.conflict && added.conflict === "unavailable");
  const next = "user:"+randomUUID();
  await a.catalog(2,[{kind:"product",id:next,name:"Кабачок"}]);
  await b.callSync({protocol:2,clientId:randomUUID(),sequence:1,operations:[operation("import",{items:[]})]});
  assert.equal((await a.write({kind:"removeProduct",id:next})).conflict,"devices");
});

async function setupSync() {
  const [owner, guest] = await Promise.all([account(), account()]);
  const {family} = await call(owner, create);
  const guestId = await seed(family, guest);
  const request = (user, membershipId) => (operations, error, extra) => call(user,
    {protocol:1, familyId:family.id, membershipId, operations, ...extra}, error, "familySync");
  return {owner, guest, family, send:request(owner, family.members[0].membershipId), join:request(guest, guestId)};
}

test("catalog: independent revisions, merge, replay, aliases and legacy purchases", async () => {
  const {owner, guest, family, send, join} = await setupSync();
  const client = user => {
    const membershipId = user === owner ? family.members[0].membershipId :
      guestId;
    const base = { protocol:3, clientId:randomUUID(), familyId:family.id, membershipId };
    const request = (data, error) => call(user, {...base, ...data}, error, "familySync");
    return {
      page: after => request({after}),
      write: (sequence, changes, initial = false, operationId = randomUUID(), error) =>
        request({sequence, changes, initial, operationId}, error),
    };
  };
  const guestId = (await db.doc("users/"+guest.uid).get()).get("membershipId");
  const a = client(owner), b = client(guest);
  const product = (name, id = "user:"+randomUUID()) => ({kind:"product", id, name});
  const category = name => ({...product(name), kind:"category"});
  const pref = (id, fields) => ({kind:"preference", id, ...fields});
  const alias = (id, remove = false) => ({kind:"alias", id, name:"Масло", remove});
  const first = product("Картофель молодой"), second = product("Молодая картошка");
  const duplicate = product("  картофель   МОЛОДОЙ ");
  const ca = category("Огород"), cb = category("ОГОРОД");
  assert.equal((await a.page(0)).revision, 0);
  const op = randomUUID();
  const initial = [ca, first, pref(first.id, {category:ca.id}), pref("b0001",{name:"Картошка"}),
    alias(first.id)];
  await a.write(1, initial, true, op);
  await b.write(1, [cb, duplicate, second, alias(second.id), pref(duplicate.id,{category:"fruit"}),
    pref("b0001",{name:"Картофелина"})], true);
  assert.equal((await a.write(1, initial, true, op)).accepted, 1);
  await a.write(1, [second], true, op, "INVALID_ARGUMENT");
  const pages = await a.page(0);
  assert.equal(pages.revision, 2);
  const events = pages.pages[1].events;
  assert.equal(events.find(e => e.from === duplicate.id).id, first.id);
  assert.equal(events.find(e => e.from === cb.id).id, ca.id);
  assert.equal(events.find(e => e.id === first.id && e.kind === "preference").category, ca.id);
  assert.ok(events.some(e => e.id === second.id && e.kind === "product"));
  assert.ok(events.some(e => e.kind === "alias" && e.name === "Картофелина"));
  await Promise.all([a.write(2,[pref(first.id,{name:"Ранняя"})]), b.write(2,[pref(duplicate.id,{category:"fruit"})])]);
  const last = (await a.page(2)).pages.at(-1).events[0];
  assert.equal(last.category,"fruit");
  assert.equal(last.name,"Ранняя");
  await a.write(3,[alias(first.id,true),pref(first.id,{name:"Свежая"})]);
  await b.write(3,[pref(duplicate.id,{name:"Новая"})]);
  assert.equal((await a.page(5)).pages[0].events[0].name,"Новая");
  assert.equal((await db.doc("families/"+family.id+"/sync/list").get()).exists,false);
  const legacy = item("Старая", {productId:first.id});
  const old = await send([operation("import",{items:[legacy]})], undefined,
    {protocol:2, clientId:randomUUID(), sequence:1});
  assert.equal(old.catalogRevision,6);
  await join([operation("add",{items:[item("Старая картошка",{productId:first.id})]})]);
  assert.equal((await a.page(0)).revision,6);
  await a.write(4,[pref(first.id,{category:"user:"+randomUUID()})],false,randomUUID(),"INVALID_ARGUMENT");
  await a.write(4,[{kind:"delete", id:first.id}],false,randomUUID(),"INVALID_ARGUMENT");
  await a.write(4,[{...first, additions:42}],false,randomUUID(),"INVALID_ARGUMENT");
  await a.write(4,[alias("b9999")],false,randomUUID(),"INVALID_ARGUMENT");
  const many = Array.from({length:360}, (_,i) => product("Товар "+i));
  for (let i=0; i<9; i++) await a.write(i+4,many.slice(i*40,i*40+40),true);
  const part = await b.page(6);
  assert.equal(part.pages.length,8);
  assert.equal((await b.page(14)).pages[0].events.length,40);
  const rename = (name) => [product(name, first.id), pref(first.id, {name})];
  const renameId = randomUUID();
  const renamed = await a.write(13, rename("Картофель с фермы"), false, renameId);
  assert.equal((await a.write(13, rename("Картофель с фермы"), false, renameId)).accepted, renamed.accepted);
  const received = await b.page(renamed.accepted - 1);
  assert.equal(received.pages.length, 1);
  const additions = page => page.events.filter(e => e.kind === "alias" && !e.remove);
  assert.deepEqual(additions(received.pages[0]), [
    {kind:"alias", id:first.id, name:first.name, remove:false},
  ]);
  assert.equal(received.pages[0].events.find(e => e.kind === "product").name, "Картофель с фермы");
  await a.write(14, rename("  КАРТОФЕЛЬ  С ФЕРМЫ "));
  await a.write(15, [...rename(second.name), alias(first.id)]);
  const [format, conflict] = (await b.page(renamed.accepted)).pages;
  assert.deepEqual(additions(format), []);
  assert.deepEqual(additions(conflict), [alias(first.id)]);
  assert.equal(conflict.events.find(e => e.kind === "product").name, "  КАРТОФЕЛЬ  С ФЕРМЫ ");
  assert.equal(conflict.events.find(e => e.kind === "preference").name, "  КАРТОФЕЛЬ  С ФЕРМЫ ");
  await b.write(4, [pref("b0001", {name:"Картошечка домашняя"})]);
  await b.write(5, [pref("b0001", {name:null})]);
  const [override, reset] = (await a.page(conflict.revision)).pages;
  assert.deepEqual(additions(override), [{kind:"alias", id:"b0001", name:"Картошка", remove:false}]);
  assert.deepEqual(additions(reset), []);
  assert.equal(reset.events[0].name, null);
  await db.doc("users/"+guest.uid).update({membershipId:randomUUID()});
  await assert.rejects(b.page(0), /PERMISSION_DENIED/);
});

test("sync: scoped clear, private undo, lost replies and concurrent changes", async () => {
  const {send, join, family, guest} = await setupSync();
  const clientId = randomUUID();
  const sync = (sequence, op, error) => send([op],error,{protocol:2,clientId,sequence});
  const milk = item("Молоко"), bread = item("Хлеб"), salt = item("Соль"), cheese = item("Сыр");
  await sync(1,operation("import",{items:[milk,bread,salt,cheese]}));
  const purchase = await sync(2,operation("patch",{id:milk.id,fields:{purchased:true}}));
  const event = purchase.items.find(row=>row.id===milk.id).eventId;
  const ids = [milk,bread,salt,cheese].map(row=>row.id);
  const clear = operation("clear",{ids,cutoff:2,base:2});
  const added = item("Яблоко");
  const alias = item("Молоко",{purchased:true});
  await join([operation("add",{items:[added]}),operation("patch",{id:bread.id,fields:{quantity:"4"}}),
    operation("patch",{id:salt.id,fields:{purchased:true}}),operation("add",{items:[alias]}),
    operation("delete",{id:cheese.id})]);
  const merged = await sync(3,clear);
  assert.deepEqual(merged.acknowledgements[0].ignored,ids);
  assert.deepEqual(await sync(3,clear),merged);
  assert.equal(merged.items.find(row=>row.id===bread.id).quantity,"4");
  assert.ok(merged.items.find(row=>row.id===salt.id).purchased);
  assert.ok(merged.items.find(row=>row.id===added.id));
  const next = operation("clear",{ids:[milk.id,bread.id],base:merged.revision,cutoff:merged.revision});
  const removed = await sync(4,next);
  assert.equal(removed.items.length,2);
  assert.deepEqual(await sync(4,next),removed);
  const fresh = [randomUUID(),randomUUID()];
  const undo = operation("undo",{source:next.operationId,ids:next.ids,fresh,base:removed.revision});
  const guestClient = randomUUID();
  await join([operation("import",{items:[]})],undefined,{protocol:2,clientId:guestClient,sequence:1});
  const denied = await join([undo],undefined,{protocol:2,clientId:guestClient,sequence:2});
  assert.deepEqual(denied.acknowledgements[0].ignored,undo.ids);
  const replacement = item("Хлеб",{quantity:"9"});
  await join([operation("add",{items:[replacement]})]);
  const restored = await sync(5,undo);
  assert.deepEqual(await sync(5,undo),restored);
  assert.deepEqual(restored.acknowledgements[0].ignored,[bread.id]);
  assert.equal(restored.items.find(row=>row.id===fresh[0]).eventId,event);
  assert.equal(restored.items.find(row=>row.id===replacement.id).quantity,"9");
  assert.equal(restored.items.length,4);
  const stale = await join([operation("patch",{id:alias.id,fields:{quantity:"7"}}),
    operation("add",{items:[milk]})]);
  assert.equal(stale.items.find(row=>row.id===fresh[0]).quantity,null);
  assert.equal(stale.items.length,4);
  const ref = db.doc("families/"+family.id);
  assert.equal((await ref.collection("events").get()).size,2);
  const repeated = await sync(6,operation("undo",{...undo,operationId:randomUUID(),fresh:[randomUUID(),randomUUID()]}));
  assert.deepEqual(repeated.acknowledgements[0].ignored,undo.ids);
  await sync(7,{...clear,ids:[milk.id,milk.id]},"INVALID_ARGUMENT");
  await sync(7,{...undo,fresh:[milk.id,randomUUID()]},"INVALID_ARGUMENT");
  await send([clear],"INVALID_ARGUMENT");
  const current = (await call(guest,get)).family;
  await call(guest,change(current,guest,"leave"));
  await join([clear],"INVALID_ARGUMENT");
  await join([operation("delete",{id:added.id})],"PERMISSION_DENIED");
});

test("sync: own offline purchase, clear and undo preserve the event", async () => {
  const {send, family, owner} = await setupSync();
  const clientId = randomUUID();
  const sync = (sequence, op) => send([op],undefined,{protocol:2,clientId,sequence});
  const milk = item("Молоко");
  await sync(1,operation("import",{items:[milk]}));
  const buy = await sync(2,operation("patch",{id:milk.id,fields:{purchased:true}}));
  const clear = operation("clear",{ids:[milk.id],base:2,cutoff:1});
  assert.equal((await sync(3,clear)).items.length,0);
  const undo = operation("undo",{source:clear.operationId,ids:clear.ids,fresh:[randomUUID()],base:3});
  const restored = await sync(4,undo);
  assert.equal(restored.items[0].eventId,buy.items[0].eventId);
  assert.equal(restored.items[0].purchased,true);
  await call(owner,change((await call(owner,get)).family,owner,"leave"),"PERMISSION_DENIED");
});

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

test("sync: checkpoint survives repeated compaction, lost responses and retired UUIDs", async () => {
  const {family, send, join} = await setupSync();
  const clientId = randomUUID();
  const sync = (sequence, op, error) => send([op],error,{protocol:2,clientId,sequence});
  const row = item("Чай");
  const imported = operation("import",{items:[row]});
  const first = await sync(1, imported);
  assert.deepEqual(await sync(1, imported), first);
  await sync(1, {...imported,items:[item("Другой")]},"INVALID_ARGUMENT");
  await sync(2, imported,"INVALID_ARGUMENT");
  const alias = item("Чай");
  const merge = operation("add",{items:[alias]});
  await sync(2,merge);
  assert.equal((await sync(2,merge)).acknowledgements[0].aliases[alias.id],row.id);
  await sync(1,imported,"OUT_OF_RANGE");
  await sync(2,{...merge,items:[item("Другой")]},"INVALID_ARGUMENT");
  await join([merge],"PERMISSION_DENIED",{protocol:2,clientId,sequence:2});
  const buy = operation("patch",{id:alias.id,fields:{purchased:true}});
  await sync(3,buy);
  const event = (await sync(3,buy)).items[0].eventId;
  assert.ok(event);
  const ref = db.doc("families/"+family.id);
  assert.equal((await ref.collection("events").get()).size,1);
  for (let i=4;i<=10;i++) {
    const patch = operation("patch",{id:alias.id,fields:{quantity:String(i)}});
    await sync(i,patch);
    assert.equal((await sync(i,patch)).revision,i);
    await sync(3,buy,"OUT_OF_RANGE");
  }
  assert.equal((await ref.collection("clients").get()).size,1);
  assert.equal((await ref.collection("receipts").get()).size,0);
  await sync(11,operation("patch",{id:row.id,fields:{purchased:false}}));
  await sync(12,operation("delete",{id:row.id}));
  for (const old of [row, alias]) {
    assert.equal((await join([operation("add",{items:[old]})])).items.length,0);
  }
  const events = await ref.collection("events").orderBy("revision").get();
  assert.equal(events.size,2);
  assert.equal(events.docs[1].get("cancel"),event);
  assert.equal(JSON.parse((await ref.collection("sync").doc("list").get()).get("snapshot")).length,0);
});

test("sync: full list cancellation fences delayed requests without consuming sequence", async () => {
  const {send, join, family} = await setupSync();
  const clientId = randomUUID();
  const envelope = {protocol:2, clientId, sequence:1};
  const rows = Array.from({length:200},(_,i)=>item("Товар "+i));
  await send([operation("import",{items:rows})],undefined,envelope);
  envelope.sequence = 2;
  const add = operation("add",{items:[item("Чай")]});
  const {fullHash} = await send([add],"FAILED_PRECONDITION",envelope);
  const check = {...envelope, recover:fullHash};
  await send([{...add, items:[item("Сок")]}],"INVALID_ARGUMENT",check);
  await join([add],"INVALID_ARGUMENT",check);
  const guestId = randomUUID();
  await join([operation("import",{items:[]})],undefined,{...envelope,clientId:guestId,sequence:1});
  const guest = {...envelope,clientId:guestId};
  const rejected = await join([add],"FAILED_PRECONDITION",guest);
  const guestMember = (await db.doc("families/"+family.id).collection("members").get())
    .docs.find(doc=>doc.id !== family.members[0].uid);
  await guestMember.ref.update({membershipId:randomUUID()});
  await join([add],"PERMISSION_DENIED",{...guest,recover:rejected.fullHash});
  await guestMember.ref.update({membershipId:guestMember.get("membershipId")});
  const proof = await send([add],undefined,check);
  assert.deepEqual(proof.cancellation,{clientId, sequence:2, hash:fullHash,
    operationId:add.operationId, id:add.items[0].id});
  assert.equal(proof.items.length,200);
  const checkpoint = db.doc("families/"+family.id+"/clients/"+clientId);
  assert.equal((await checkpoint.get()).get("sequence"),1);
  await join([operation("delete",{id:rows[0].id})]);
  assert.deepEqual((await send([add],undefined,check)).cancellation,proof.cancellation);
  await send([add],"INVALID_ARGUMENT",envelope);
  const merge = operation("add",{items:[item(rows[1].name)]});
  const applied = await send([merge],undefined,envelope);
  assert.equal(applied.acknowledgements[0].aliases[merge.items[0].id],rows[1].id);
  const hash = (await checkpoint.get()).get("hash");
  assert.deepEqual(await send([merge],undefined,{...envelope,recover:hash}),applied);
  await send([add],"INVALID_ARGUMENT",check);
  assert.equal((await checkpoint.get()).get("cancelled"),undefined);
  assert.equal((await checkpoint.get()).get("sequence"),2);
});

test("sync: atomic capacity failure and retry after freeing space", async () => {
  const {send, join} = await setupSync();
  const rows = Array.from({length:200},(_,i)=>item("Товар "+i));
  const imported = operation("import",{items:rows});
  await send([imported]);
  const first = operation("patch",{id:rows[0].id,fields:{quantity:"3"}});
  const extra = operation("add",{items:[item("Чай")]});
  await send([first,extra],"FAILED_PRECONDITION");
  assert.equal((await send([imported])).items[0].quantity,null);
  await join([operation("delete",{id:rows[1].id})]);
  assert.equal((await send([first,extra])).items.length,200);
  await send([operation("import",{items:rows.map((r,i)=>({...r,note:"я".repeat(500),name:"я".repeat(120),categoryName:"я".repeat(120)}))})],"INVALID_ARGUMENT");
  await send(Array.from({length:21},()=>first),"INVALID_ARGUMENT");
  await send([operation("patch",{id:rows[0].id,fields:{note:"а".repeat(501)}})],"INVALID_ARGUMENT");
});

test("sync: byte boundaries, 20 distinct operations and atomic snapshot overflow", async () => {
  const {send, family} = await setupSync();
  const clientId = randomUUID();
  const envelope = {protocol:2, clientId, sequence:1};
  const large = (index) => {
    const text = "界".repeat(120);
    return item(text, {key:"name:" + "界".repeat(251), categoryName:text, categoryId:text,
      productId:text, setId:text, setName:text, ingredientId:String(index) + text.slice(String(index).length),
      unit:text, note:"界".repeat(500), quantity:"1".repeat(32) + "." + "2".repeat(32)});
  };
  const rows = Array.from({length:200}, (_, i) => large(i));
  rows[48] = item("Крупа", {categoryName:"界".repeat(60),note:"x"});
  const imported = operation("import", {items:rows.slice(0, 49)});
  const bytes = () => Buffer.byteLength(JSON.stringify({data:{familyId:family.id,
    membershipId:family.members[0].membershipId, operations:[imported], ...envelope}}));
  const limit = 256 * 1024;
  const last = imported.items.at(-1);
  const gap = limit - bytes() + 1;
  last.note = "界".repeat(Math.floor(gap / 3)) + "x".repeat(gap % 3);
  const size = bytes();
  assert.equal(size,limit);
  last.note += "x";
  await send([imported],"INVALID_ARGUMENT",envelope);
  const ref = db.doc("families/"+family.id);
  const state = ref.collection("sync").doc("list");
  assert.equal((await state.get()).exists,false);
  last.note = last.note.slice(0,-1);
  const importedReply = await send([imported], undefined, envelope);
  assert.equal(importedReply.items.length, imported.items.length);
  const checkpoint = ref.collection("clients").doc(clientId);
  const remaining = rows.slice(imported.items.length).map(r => operation("add",{items:[r]}));
  const batch = remaining.splice(0,20);
  envelope.sequence++;
  await send([...batch, remaining[0]], "INVALID_ARGUMENT", envelope);
  assert.equal((await checkpoint.get()).get("sequence"),1);
  let reply = await send(batch, undefined, envelope);
  assert.equal(reply.acknowledgements.length,20);
  while (reply.items.length < 160) {
    envelope.sequence++;
    reply = await send(remaining.splice(0,Math.min(20,160-reply.items.length)), undefined, envelope);
  }
  const before = (await state.get()).get("snapshot");
  const revision = reply.revision;
  envelope.sequence++;
  const buy = operation("patch",{id:rows[0].id,fields:{purchased:true}});
  await send([buy,...remaining.slice(0,19)],"FAILED_PRECONDITION",envelope);
  assert.equal((await state.get()).get("snapshot"),before);
  assert.equal((await checkpoint.get()).get("sequence"),envelope.sequence-1);
  assert.equal((await ref.collection("events").get()).size,0);
  assert.equal((await ref.collection("items").get()).size,160);
  const accepted = await send([buy],undefined,envelope);
  assert.equal(accepted.revision, revision+1);
  console.log("import bytes",size,"snapshot bytes",Buffer.byteLength(before));
});

test("sync: independent checkpoints, snapshot sizes and order batch", async () => {
  const {send, join} = await setupSync();
  const clientId = randomUUID();
  const rows = Array.from({length:30},(_,i)=>item("Товар "+i,{order:i,quantity:"2",unit:"шт."}));
  const add = operation("import",{items:rows});
  const exchange = (sequence, operations) => send(operations,undefined,{protocol:2,clientId,sequence});
  const imported = await exchange(1,[add]);
  const extra = item("Мука");
  await join([operation("add",{items:[extra]})]);
  const reorder = operation("order",{ids:rows.map(r=>r.id).reverse()});
  const update = operation("patch",{id:rows[0].id,fields:{quantity:"3"}});
  const changed = await exchange(2,[reorder,update]);
  assert.equal(changed.items[0].id,extra.id);
  assert.equal(changed.items.at(-1).id,rows[0].id);
  assert.equal(changed.items.at(-1).quantity,"3");
  assert.deepEqual(changed,await exchange(2,[reorder,update]));
  const bytes = result => Buffer.byteLength(JSON.stringify({result}));
  console.log("JSON bytes", bytes(imported),bytes(changed),Buffer.byteLength(JSON.stringify(changed.items)));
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
  await read(guest,"/"+path+"/members/"+guest.uid,200);
  await read(guest,"/"+path+"/members/"+owner.uid,403);
  await read(guest,"/"+path+"/events",200);
  await read(guest,"/"+path+"/sync/list",200);
  await read(owner,"/"+path+"/items/"+op.items[0].id,403,"PATCH",{fields:{}});
  for (const secret of ["receipts","retired","members"]) await read(owner,"/"+path+"/"+secret,403);
  await read(owner,"/invitations",403);
  await read(owner,"/syncQuotas",403);
  await read(owner,"/catalogQuotas",403);
  await read(owner,"/"+path+"/sync/catalog",403);
  await read(owner,"/"+path+"/catalogPages",403);
  await read(owner,":runQuery",403,"POST",{structuredQuery:{from:[{collectionId:"items",allDescendants:true}]}});
  const outsider = await account();
  await read(outsider,"/"+path+"/items",403);
  const current = (await call(owner,get)).family;
  await call(owner,change(current,owner,"remove",{target:current.members.find(m=>m.uid===guest.uid).membershipId}));
  await join([op],"PERMISSION_DENIED");
  await read(guest,"/"+path+"/items",403);
  await read(guest,"/"+path+"/members/"+guest.uid,403);
  await read(guest,"/"+path+"/events",403);
  await db.doc("syncQuotas/"+owner.uid).set({attempts:Array(30).fill(Date.now())});
  await send([op],"RESOURCE_EXHAUSTED");
});
