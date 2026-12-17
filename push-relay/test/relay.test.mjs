import assert from "node:assert/strict";
import { createCipheriv, createDecipheriv, generateKeyPairSync, verify } from "node:crypto";
import { readFileSync } from "node:fs";
import test from "node:test";
import worker from "../src/worker.mjs";

const ORIGIN = "https://relay.example.test";
const NOTIFY_PATH = "/v2/notify/";
const TOKEN = "Aaa_Test:0-" + "Z_a-a9".repeat(24);
const REF = "0f8fad5b-d9cb-469f-a165-70867728950e";
const OAUTH_URL = "https://oauth2.googleapis.com/token";
const FCM_URL = "https://fcm.googleapis.com/v1/projects/test-project/messages:send";
const FCM_DETAIL = "type.googleapis.com/google.firebase.fcm.v1.FcmError";
const BAD_REQUEST = "type.googleapis.com/google.rpc.BadRequest";
const NOW = 1795644290123;
const NOW_S = Math.floor(NOW / 1000);
const EXPIRES_S = NOW_S + 30 * 24 * 60 * 60;

// Deterministic test-only bytes; not deployable secrets. The RSA key exists only in this test process.
const CURRENT_KEY = Buffer.alloc(32, 1);
const PREVIOUS_KEY = Buffer.alloc(32, 2);
const PHONE_KEY = Buffer.alloc(32, 3);
const RSA = generateKeyPairSync("rsa", { modulusLength: 2048 });
const PRIVATE_PEM = RSA.privateKey.export({ type: "pkcs8", format: "pem" });

let fixtureAccounts = 0;
const allow = () => ({ limit: async () => ({ success: true }) });
function env(override = {}) {
    return {
        SEAL_KEY: CURRENT_KEY.toString("base64"),
        FCM_PROJECT_ID: "test-project",
        FCM_CLIENT_EMAIL: `fixture-${++fixtureAccounts}@test-project.iam.gserviceaccount.com`,
        FCM_PRIVATE_KEY: PRIVATE_PEM.replace(/\n/g, "\\n"),
        REGISTER_LIMITER: allow(),
        NOTIFY_LIMITER: allow(),
        NOTIFY_BUDGET: allow(),
        ...override,
    };
}

function post(path, value, bindings, headers = {}) {
    return worker.fetch(new Request(new URL(path, ORIGIN), {
        method: "POST",
        headers: { "content-type": "application/json", ...headers },
        body: JSON.stringify(value),
    }), bindings);
}

async function register(bindings, token = TOKEN, ref = REF) {
    const response = await post("/v2/register", { token, environment: "fcm", ref }, bindings);
    assert.equal(response.status, 200);
    assert.equal(response.headers.get("cache-control"), "no-store");
    const registration = await response.json();
    assert.deepEqual(Object.keys(registration).sort(), ["callbackURL", "expiresAt"]);
    assert.equal(new URL(registration.callbackURL).origin, ORIGIN);
    assert.match(new URL(registration.callbackURL).pathname, /^\/v2\/notify\/[A-Za-z0-9_-]{1,1024}$/);
    assert.ok(!registration.callbackURL.includes(token));
    return registration;
}

const oauthOK = (expires = 3599) => Response.json({
    access_token: "offline-access-token",
    expires_in: expires,
    token_type: "Bearer",
});
const fcmOK = () => Response.json({ name: "projects/test-project/messages/1" });
const fcmError = (status, ...details) => Response.json({ error: { code: status, details } }, { status });
const fcmCode = (errorCode) => ({ "@type": FCM_DETAIL, errorCode });

function mockProvider(t, send = fcmOK, oauth = oauthOK) {
    const calls = [];
    t.mock.method(globalThis, "fetch", async (url, init) => {
        calls.push({ url, init });
        assert.equal(init.redirect, "manual");
        assert.ok(init.signal instanceof AbortSignal);
        if (url === OAUTH_URL) return oauth();
        if (url === FCM_URL) return send();
        throw new Error("Unexpected provider endpoint");
    });
    return calls;
}

// Implements the upstream wire layouts with Node's native crypto API, independently of the Worker.
function encrypt(key, aad, text) {
    const iv = Buffer.alloc(12, 4);
    const cipher = createCipheriv("aes-256-gcm", key, iv);
    cipher.setAAD(Buffer.from(aad));
    return Buffer.concat([iv, cipher.update(JSON.stringify(text), "utf8"), cipher.final(), cipher.getAuthTag()]);
}

function fixtureCallback({ key = CURRENT_KEY, version = 3, aad = "opencode-notify-route-v2", fields = {} } = {}) {
    const envelope = { v: 2, t: TOKEN, e: "fcm", r: REF, x: EXPIRES_S, ...fields };
    return NOTIFY_PATH + Buffer.concat([Buffer.of(version), encrypt(key, aad, envelope)]).toString("base64url");
}

function openCallback(path, key) {
    const sealed = Buffer.from(path.slice(NOTIFY_PATH.length), "base64url");
    assert.equal(sealed[0], 3);
    const decipher = createDecipheriv("aes-256-gcm", key, sealed.subarray(1, 13));
    decipher.setAAD(Buffer.from("opencode-notify-route-v2"));
    decipher.setAuthTag(sealed.subarray(-16));
    return JSON.parse(Buffer.concat([decipher.update(sealed.subarray(13, -16)), decipher.final()]).toString("utf8"));
}

const alert = {
    v: 1, type: "turn", id: "ses_a", time: NOW, sessionID: "ses_a", directory: "/test/repo",
    title: "Test", body: "Finished", data: { outcome: "succeeded", messageID: "msg_result", idleMessageID: "msg_idle" },
};
const clear = { v: 1, type: "clear", ids: ["ses_a"], time: NOW };
const makeBox = (message) => encrypt(PHONE_KEY, `OpenCode mobile notifications v2:${REF}`, message).toString("base64");
const BOX = makeBox(alert);

test("mints HTTPS, no-store, randomized authenticated callbacks with the upstream v2 layout and TTL", async (t) => {
    t.mock.method(Date, "now", () => NOW);
    const calls = mockProvider(t);
    const bindings = env();
    const first = await register(bindings);
    const second = await register(bindings);
    assert.notEqual(first.callbackURL, second.callbackURL);
    assert.equal(first.expiresAt, new Date(EXPIRES_S * 1000).toISOString());
    assert.deepEqual(openCallback(new URL(first.callbackURL).pathname, CURRENT_KEY), {
        v: 2, t: TOKEN, e: "fcm", r: REF, x: EXPIRES_S,
    });
    assert.equal(calls.length, 0);
    const response = await post("/v2/register", { token: TOKEN, environment: "fcm", ref: REF }, bindings, {
        "x-forwarded-host": "elsewhere.example.test",
        "x-forwarded-proto": "http",
    });
    assert.equal(new URL((await response.json()).callbackURL).origin, ORIGIN);
});

test("accepts a pinned-server-style encrypted alert and silent clear; sends only identical FCM envelopes", async (t) => {
    t.mock.method(Date, "now", () => NOW);
    const calls = mockProvider(t);
    const bindings = env({ FCM_PRIVATE_KEY: PRIVATE_PEM });
    const path = fixtureCallback();
    const clearBox = makeBox(clear);
    for (const payload of [{ box: BOX }, { box: clearBox, silent: true }, { box: BOX, silent: false }, {}]) {
        const response = await post(path, payload, bindings);
        assert.equal(response.status, 202);
        assert.deepEqual(await response.json(), { status: "sent" });
    }

    assert.deepEqual(calls.map(({ url }) => url), [OAUTH_URL, FCM_URL, FCM_URL, FCM_URL, FCM_URL]);
    for (const [index, call] of calls.slice(1).entries()) {
        const expected = {
            token: TOKEN,
            android: { priority: index === 1 ? "NORMAL" : "HIGH", ttl: "3600s" },
        };
        if (index !== 3) expected.data = { opencode: JSON.stringify({ v: 2, ref: REF, box: index === 1 ? clearBox : BOX }) };
        assert.deepEqual(JSON.parse(call.init.body), { message: expected });
        assert.equal(call.init.headers.authorization, "Bearer offline-access-token");
    }
});

test("verifies the RS256 Google assertion, reuses tokens and refreshes them after their returned lifetime", async (t) => {
    let time = NOW;
    t.mock.method(Date, "now", () => time);
    const bindings = env();
    const calls = mockProvider(t, fcmOK, () => oauthOK(10));
    const path = fixtureCallback();
    assert.equal((await post(path, { box: BOX }, bindings)).status, 202);

    const form = calls[0].init.body;
    assert.equal(calls[0].init.headers["content-type"], "application/x-www-form-urlencoded");
    assert.equal(form.get("grant_type"), "urn:ietf:params:oauth:grant-type:jwt-bearer");
    const [header, claims, signature] = form.get("assertion").split(".");
    const readPart = (part) => JSON.parse(Buffer.from(part, "base64url").toString("utf8"));
    assert.deepEqual(readPart(header), { alg: "RS256", typ: "JWT" });
    assert.deepEqual(readPart(claims), {
        iss: bindings.FCM_CLIENT_EMAIL,
        scope: "https://www.googleapis.com/auth/firebase.messaging",
        aud: OAUTH_URL,
        iat: NOW_S,
        exp: NOW_S + 3600,
    });
    assert.ok(verify("sha256", Buffer.from(`${header}.${claims}`), RSA.publicKey, Buffer.from(signature, "base64url")));
    time += 1_000;
    assert.equal((await post(path, { box: BOX }, bindings)).status, 202);
    time += 10_000;
    assert.equal((await post(path, { box: BOX }, bindings)).status, 202);
    assert.deepEqual(calls.map(({ url }) => url), [OAUTH_URL, FCM_URL, FCM_URL, OAUTH_URL, FCM_URL]);
});

test("maps only confirmed FCM token failures to gone; authentication and project errors stay retryable", async (t) => {
    t.mock.method(Date, "now", () => NOW);
    const badRequest = { "@type": BAD_REQUEST, fieldViolations: [] };
    const replies = [
        [fcmError(404, fcmCode("UNREGISTERED")), 410],
        [fcmError(400, fcmCode("INVALID_ARGUMENT")), 410],
        [fcmError(404), 502],
        [fcmError(400, badRequest), 502],
        [fcmError(400, badRequest, fcmCode("INVALID_ARGUMENT")), 502],
        [fcmError(403, fcmCode("SENDER_ID_MISMATCH")), 502],
        [fcmError(429, fcmCode("QUOTA_EXCEEDED")), 502],
        [fcmError(503), 502],
        [fcmError(401), 502],
        [fcmOK(), 202],
    ];
    let index = 0;
    const bindings = env();
    const calls = mockProvider(t, () => replies[index][0]);
    for (const [, expected] of replies) {
        const response = await post(fixtureCallback(), { box: BOX }, bindings);
        assert.equal(response.status, expected);
        assert.deepEqual(await response.json(), { status: expected === 410 ? "gone" : expected === 502 ? "failed" : "sent" });
        index++;
    }
    assert.equal(calls.filter(({ url }) => url === OAUTH_URL).length, 2);
});

test("refused OAuth and redirects fail without sending or returning upstream response data", async (t) => {
    t.mock.method(Date, "now", () => NOW);
    const bindings = env();
    let oauth = new Response(TOKEN, { status: 302, headers: { location: "https://elsewhere.example.test/" } });
    const calls = mockProvider(t, () => new Response(null, {
        status: 302, headers: { location: "https://elsewhere.example.test/" },
    }), () => oauth);
    assert.deepEqual(await (await post(fixtureCallback(), { box: BOX }, bindings)).json(), { status: "failed" });
    assert.deepEqual(calls.map(({ url }) => url), [OAUTH_URL]);
    oauth = oauthOK();
    const response = await post(fixtureCallback(), { box: BOX }, bindings);
    assert.equal(response.status, 502);
    assert.deepEqual(await response.json(), { status: "failed" });
    assert.deepEqual(calls.map(({ url }) => url), [OAUTH_URL, OAUTH_URL, FCM_URL]);
});

test("does not send for expired, forged, noncanonical, old route or legacy APNs capabilities", async (t) => {
    t.mock.method(Date, "now", () => NOW);
    const calls = mockProvider(t);
    const livePath = fixtureCallback();
    const forged = Buffer.from(livePath.slice(NOTIFY_PATH.length), "base64url");
    forged[forged.length - 1] ^= 0x01;
    const aliasSource = fixtureCallback({ fields: { r: "ab" } }).slice(NOTIFY_PATH.length);
    const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    assert.notEqual(aliasSource.length % 4, 0);
    const noncanonical = aliasSource.slice(0, -1) + alphabet[alphabet.indexOf(aliasSource.at(-1)) + 1];
    assert.deepEqual(Buffer.from(noncanonical, "base64url"), Buffer.from(aliasSource, "base64url"));
    const bindings = env();
    const expired = await post(fixtureCallback({ fields: { x: NOW_S } }), { box: BOX }, bindings);
    assert.equal(expired.status, 410);
    assert.deepEqual(await expired.json(), { status: "expired" });
    for (const path of [
        NOTIFY_PATH + forged.toString("base64url"),
        NOTIFY_PATH + noncanonical,
        livePath.replace("/v2/", "/v1/"),
        fixtureCallback({ version: 2 }),
        fixtureCallback({ aad: "opencode-notify-v2" }),
        fixtureCallback({ fields: { v: 1 } }),
        fixtureCallback({ fields: { e: "production" } }),
        NOTIFY_PATH + "A".repeat(1025),
    ]) {
        assert.equal((await post(path, { box: BOX }, bindings)).status, 404, path.slice(0, 20));
    }
    assert.equal(calls.length, 0);
});

test("previous key opens old callbacks while newly issued ones use the current key", async (t) => {
    t.mock.method(Date, "now", () => NOW);
    mockProvider(t);
    const old = fixtureCallback({ key: PREVIOUS_KEY });
    const bindings = env({ SEAL_KEY_PREVIOUS: PREVIOUS_KEY.toString("base64") });
    assert.equal((await post(old, { box: BOX }, bindings)).status, 202);
    assert.equal((await post(old, { box: BOX }, env())).status, 404);
    const minted = new URL((await register(bindings)).callbackURL).pathname;
    assert.equal(openCallback(minted, CURRENT_KEY).t, TOKEN);
    assert.throws(() => openCallback(minted, PREVIOUS_KEY));
});

test("enforces body and box limits, rejects plaintext and malformed or noncanonical payloads", async (t) => {
    t.mock.method(Date, "now", () => NOW);
    const calls = mockProvider(t);
    const bindings = env();
    const path = fixtureCallback();
    for (const payload of [
        null, [], "payload", { title: "plaintext" }, { box: BOX, ref: REF }, { silent: true },
        { box: BOX, title: "plaintext" }, { box: BOX, silent: "true" },
        { box: BOX + "\n" }, { box: Buffer.alloc(28).toString("base64") },
        { box: Buffer.alloc(2701).toString("base64") },
        { box: Buffer.alloc(29).toString("base64").replace(/A=$/, "B=") },
        { box: Buffer.alloc(29).toString("base64").replace(/=$/, "") },
    ]) assert.equal((await post(path, payload, bindings)).status, 400, JSON.stringify(payload).slice(0, 40));

    assert.equal((await post(path, { box: "A".repeat(8192) }, bindings)).status, 413);
    assert.equal((await post(path, { box: BOX }, bindings, { "content-length": "8193" })).status, 413);
    assert.equal((await post("/v2/register", { token: "A".repeat(1024), ref: REF, environment: "fcm" }, bindings)).status, 413);
    const malformed = new Request(`${ORIGIN}${path}`, { method: "POST", body: Uint8Array.of(0xff) });
    assert.equal((await worker.fetch(malformed, bindings)).status, 400);
    assert.equal(calls.length, 0);

    const max = await register(bindings, "X".repeat(512), "r".repeat(64));
    assert.equal((await post(max.callbackURL, { box: Buffer.alloc(2700).toString("base64") }, bindings)).status, 202);
    const content = JSON.parse(calls.at(-1).init.body).message.data;
    assert.ok(Buffer.byteLength(JSON.stringify(content)) < 4096);
});

test("accepts only FCM registrations and exposes no legacy, HTTP or cacheable API", async (t) => {
    const calls = mockProvider(t);
    const bindings = env();
    const normal = { token: TOKEN, environment: "fcm", ref: REF };
    for (const change of [
        { environment: "production" }, { environment: "development" }, { token: "T".repeat(99) },
        { token: "T".repeat(513) }, { token: TOKEN + "/" }, { ref: "" }, { ref: "r".repeat(65) }, { ref: "a_b" },
    ]) assert.equal((await post("/v2/register", { ...normal, ...change }, bindings)).status, 400);
    assert.equal((await post("/v1/register", normal, bindings)).status, 404);
    assert.equal((await post("http://relay.example.test/v2/register", normal, bindings)).status, 400);
    const health = await worker.fetch(new Request(ORIGIN), bindings);
    assert.equal(await health.text(), "ok");
    assert.equal(health.headers.get("cache-control"), "no-store");
    const head = await worker.fetch(new Request(ORIGIN, { method: "HEAD" }), bindings);
    assert.equal(await head.text(), "");
    assert.equal(calls.length, 0);
});

test("limits the same case-sensitive device across refs, sends and silent clears, and caps shared FCM traffic", async (t) => {
    t.mock.method(Date, "now", () => NOW);
    const calls = mockProvider(t);
    const attempts = { register: [], notify: [], budget: [] };
    let registrationOK = true;
    let notifyOK = true;
    let budgetOK = true;
    const record = (name, decide) => ({ async limit({ key }) {
        attempts[name].push(key);
        return { success: decide() };
    } });
    const bindings = env({
        REGISTER_LIMITER: record("register", () => registrationOK),
        NOTIFY_LIMITER: record("notify", () => notifyOK),
        NOTIFY_BUDGET: record("budget", () => budgetOK),
    });
    const first = await register(bindings);
    const second = await register(bindings, TOKEN, "another-ref");
    await register(bindings, TOKEN.toLowerCase());
    assert.equal(attempts.register[0], attempts.register[1]);
    assert.notEqual(attempts.register[0], attempts.register[2]);
    assert.match(attempts.register[0], /^[A-Za-z0-9_-]{43}$/);
    assert.equal(calls.length, 0);

    registrationOK = false;
    assert.equal((await post("/v2/register", { token: TOKEN, environment: "fcm", ref: REF }, bindings)).status, 429);
    assert.equal((await post(first.callbackURL, { box: BOX }, bindings)).status, 202);
    budgetOK = false;
    assert.equal((await post(second.callbackURL, { box: BOX, silent: true }, bindings)).status, 429);
    notifyOK = false;
    assert.equal((await post(first.callbackURL, {}, bindings)).status, 429);
    assert.deepEqual(attempts.notify, Array(3).fill(attempts.notify[0]));
    assert.notEqual(attempts.notify[0], attempts.register[0]);
    assert.deepEqual(attempts.budget, ["fcm", "fcm"]);
    assert.deepEqual(calls.map(({ url }) => url), [OAUTH_URL, FCM_URL]);
});

test("required limiter and seal configuration fails closed; absent FCM configuration fails without provider access", async (t) => {
    t.mock.method(Date, "now", () => NOW);
    const calls = mockProvider(t);
    const registration = { token: TOKEN, environment: "fcm", ref: REF };
    assert.equal((await post("/v2/register", registration, env({ SEAL_KEY: "not-a-key" }))).status, 500);
    assert.equal((await post("/v2/register", registration, env({ REGISTER_LIMITER: undefined }))).status, 500);
    assert.equal((await post(fixtureCallback(), {}, env({ NOTIFY_LIMITER: undefined }))).status, 500);
    assert.equal((await post(fixtureCallback(), {}, env({ NOTIFY_BUDGET: undefined }))).status, 500);
    assert.equal((await post(fixtureCallback(), {}, env({ FCM_PROJECT_ID: undefined }))).status, 502);
    assert.equal(calls.length, 0);
});

test("the deployment template disables request observability and declares the required bindings", () => {
    const config = JSON.parse(readFileSync(new URL("../wrangler.jsonc", import.meta.url), "utf8"));
    assert.equal(config.main, "src/worker.mjs");
    assert.deepEqual(config.observability, { enabled: false, logs: { enabled: false }, traces: { enabled: false } });
    assert.deepEqual(config.ratelimits.map(({ name, simple }) => [name, simple.limit, simple.period]), [
        ["REGISTER_LIMITER", 10, 60], ["NOTIFY_LIMITER", 20, 60], ["NOTIFY_BUDGET", 300, 60],
    ]);
    assert.equal(new Set(config.ratelimits.map(({ namespace_id }) => namespace_id)).size, config.ratelimits.length);
    assert.deepEqual(config.secrets.required, ["SEAL_KEY", "FCM_PROJECT_ID", "FCM_CLIENT_EMAIL", "FCM_PRIVATE_KEY"]);
});
