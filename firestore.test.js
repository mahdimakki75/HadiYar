const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_123";
const BOB_UID = "bob_uid_456";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

function buildValidMeta(uid, overrides = {}) {
  const now = new Date(Date.now() - 2000);
  return {
    userId: uid,
    email: "mahdi@gmail.com",
    revision: 1,
    chunkCount: 1,
    totalBytes: 2048,
    studentCount: 15,
    sessionCount: 4,
    activityCount: 2,
    payloadHash: "abc123def456",
    clientUpdatedAtMs: Date.now() - 2000,
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

function buildValidChunk(uid, overrides = {}) {
  const now = new Date(Date.now() - 2000);
  return {
    userId: uid,
    revision: 1,
    chunkIndex: 0,
    chunkCount: 1,
    chunkData: "H4sIAAAAAAAAA6tWyk0tLk5MT1WyqlZKBQAS8yW9EQAAAA==",
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

test("Unauthenticated user cannot read or write backup_meta or backup_chunks", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("backup_meta").doc("latest").get()
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("backup_meta").doc("latest").set(buildValidMeta(ALICE_UID))
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("backup_chunks").get()
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("backup_chunks").doc("chunk_0").set(buildValidChunk(ALICE_UID))
  );
});

test("Owner can create, read, list, update, and delete own backup_meta and backup_chunks", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const metaRef = aliceDb.collection("users").doc(ALICE_UID).collection("backup_meta").doc("latest");
  const chunkRef = aliceDb.collection("users").doc(ALICE_UID).collection("backup_chunks").doc("chunk_0");

  await assertSucceeds(metaRef.set(buildValidMeta(ALICE_UID)));
  await assertSucceeds(chunkRef.set(buildValidChunk(ALICE_UID)));

  await assertSucceeds(metaRef.get());
  await assertSucceeds(aliceDb.collection("users").doc(ALICE_UID).collection("backup_chunks").get());

  await assertSucceeds(
    metaRef.update({
      revision: 2,
      chunkCount: 2,
      totalBytes: 4096,
      studentCount: 20,
      payloadHash: "xyz999",
      clientUpdatedAtMs: Date.now() - 1000,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertSucceeds(
    chunkRef.update({
      revision: 2,
      chunkCount: 2,
      chunkData: "H4sIAAAAAAAAA6tWyk0tLk5MT1WyqlZKBQAS8yW9EQAAAA==2",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertSucceeds(chunkRef.delete());
  await assertSucceeds(metaRef.delete());
});

test("Cross-user access is strictly denied", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("users").doc(BOB_UID).collection("backup_meta").doc("latest").set(buildValidMeta(BOB_UID));
    await db.collection("users").doc(BOB_UID).collection("backup_chunks").doc("chunk_0").set(buildValidChunk(BOB_UID));
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(
    aliceDb.collection("users").doc(BOB_UID).collection("backup_meta").doc("latest").get()
  );
  await assertFails(
    aliceDb.collection("users").doc(BOB_UID).collection("backup_chunks").get()
  );
  await assertFails(
    aliceDb.collection("users").doc(BOB_UID).collection("backup_meta").doc("latest").set(buildValidMeta(ALICE_UID))
  );
  await assertFails(
    aliceDb.collection("users").doc(BOB_UID).collection("backup_chunks").doc("chunk_0").delete()
  );
});

test("Rejects ghost fields, immutable createdAt/userId tampering, future timestamps, and invalid bounds", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const metaRef = aliceDb.collection("users").doc(ALICE_UID).collection("backup_meta").doc("latest");
  const chunkRef = aliceDb.collection("users").doc(ALICE_UID).collection("backup_chunks").doc("chunk_0");

  // Ghost field rejected on create
  await assertFails(metaRef.set(buildValidMeta(ALICE_UID, { isAdmin: true })));
  await assertFails(chunkRef.set(buildValidChunk(ALICE_UID, { extraKey: "hack" })));

  // Future timestamp rejected
  await assertFails(
    metaRef.set(buildValidMeta(ALICE_UID, { createdAt: new Date(Date.now() + 60000) }))
  );

  // Invalid chunkCount (> 50) rejected
  await assertFails(metaRef.set(buildValidMeta(ALICE_UID, { chunkCount: 99 })));
  await assertFails(chunkRef.set(buildValidChunk(ALICE_UID, { chunkIndex: 60 })));

  // Create valid docs, then reject immutable createdAt / userId updates
  await assertSucceeds(metaRef.set(buildValidMeta(ALICE_UID)));
  await assertFails(
    metaRef.update({
      createdAt: new Date(Date.now() - 500),
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertFails(
    metaRef.update({
      userId: BOB_UID,
      updatedAt: new Date(Date.now() - 500),
    })
  );
});
