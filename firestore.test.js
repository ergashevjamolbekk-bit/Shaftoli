const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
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

test("Unauthenticated user cannot read or write daily_plans or command_logs", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("daily_plans").get());
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("command_logs").get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("daily_plans").doc("plan_1").set({
      userId: ALICE_UID,
      title: "Test reja",
      timeSlot: "09:00",
      durationMinutes: 30,
      category: "ISH",
      priority: "HIGH",
      completed: false,
      planDate: "2026-12-17",
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("Owner can create, list, toggle, edit, and delete daily_plans with Kotlin payload", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = new Date(Date.now() - 5000);
  const plansCol = aliceDb.collection("users").doc(ALICE_UID).collection("daily_plans");

  await assertSucceeds(
    plansCol.doc("plan_1").set({
      userId: ALICE_UID,
      title: "Ertalabki yugurish",
      timeSlot: "07:30",
      durationMinutes: 45,
      category: "SALOMATLIK",
      priority: "HIGH",
      notes: "Toza havoda 5 km yugurish",
      completed: false,
      planDate: "2026-12-17",
      createdAt: created,
      updatedAt: created,
    })
  );

  // List query matching Kotlin repository (unfiltered on user-scoped subcollection)
  await assertSucceeds(plansCol.get());

  // Partial update: toggle completed
  await assertSucceeds(
    plansCol.doc("plan_1").update({
      completed: true,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Partial update: edit details
  await assertSucceeds(
    plansCol.doc("plan_1").update({
      title: "Ertalabki yugurish va cho'zilish",
      durationMinutes: 60,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject ghost field / @DocumentId 'id' / immutable createdAt mutation / future timestamp
  await assertFails(
    plansCol.doc("plan_2").set({
      id: "plan_2",
      userId: ALICE_UID,
      title: "Noto'g'ri hujjat",
      timeSlot: "10:00",
      durationMinutes: 30,
      category: "ISH",
      priority: "LOW",
      completed: false,
      planDate: "2026-12-17",
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertFails(
    plansCol.doc("plan_1").update({
      createdAt: new Date(Date.now() - 100),
      updatedAt: new Date(Date.now() - 100),
    })
  );

  await assertFails(
    plansCol.doc("plan_1").update({
      completed: false,
      updatedAt: new Date(Date.now() + 60000),
    })
  );

  await assertSucceeds(plansCol.doc("plan_1").delete());
});

test("Cross-user isolation: Bob cannot read, write, or delete Alice's plans or logs", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    const db = context.firestore();
    await db.collection("users").doc(ALICE_UID).collection("daily_plans").doc("alice_plan").set({
      userId: ALICE_UID,
      title: "Alice rejasi",
      timeSlot: "11:00",
      durationMinutes: 30,
      category: "ISH",
      priority: "MEDIUM",
      completed: false,
      planDate: "2026-12-17",
      createdAt: new Date(Date.now() - 5000),
      updatedAt: new Date(Date.now() - 5000),
    });
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const alicePlans = bobDb.collection("users").doc(ALICE_UID).collection("daily_plans");
  await assertFails(alicePlans.get());
  await assertFails(alicePlans.doc("alice_plan").get());
  await assertFails(alicePlans.doc("alice_plan").update({ completed: true, updatedAt: new Date(Date.now() - 1000) }));
  await assertFails(alicePlans.doc("alice_plan").delete());
});

test("Owner can create, list, and delete command_logs; updates are denied", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const logsCol = aliceDb.collection("users").doc(ALICE_UID).collection("command_logs");

  await assertSucceeds(
    logsCol.doc("log_1").set({
      userId: ALICE_UID,
      utterance: "Telegramni och",
      actionType: "OPEN_APP",
      assistantReply: "Telegram ilovasi ochilmoqda.",
      executed: true,
      createdAt: new Date(Date.now() - 1000),
    })
  );

  await assertSucceeds(logsCol.get());
  await assertFails(logsCol.doc("log_1").update({ executed: false }));
  await assertSucceeds(logsCol.doc("log_1").delete());
});
