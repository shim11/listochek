const { test, after } = require("node:test");
const assert = require("node:assert/strict");
const { randomUUID } = require("node:crypto");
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

async function call(user, data, error) {
  const headers = { "Content-Type": "application/json" };
  if (user) headers.Authorization = "Bearer " + user.token;
  const response = await fetch("http://127.0.0.1:5001/demo-listochek/me-west1/family", {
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
