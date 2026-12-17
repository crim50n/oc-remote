import { base64url, decodeBase64, readObject, utf8 } from "./codec.mjs";

const TOKEN_URL = "https://oauth2.googleapis.com/token";
const SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
const FCM_ERROR = "type.googleapis.com/google.firebase.fcm.v1.FcmError";
const BAD_REQUEST = "type.googleapis.com/google.rpc.BadRequest";
const MAX_REPLY_BYTES = 16 * 1024;
const JWT_GRANT = "urn:ietf:params:oauth:grant-type:jwt-bearer";
const OAUTH_ALGORITHM = { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" };

// Share only a completed access token, not another Worker's request-bound fetch promise.
let access;

async function accessToken(email, pem, signal) {
    const now = Date.now();
    if (access?.email === email && access.pem === pem && access.refreshAt > now) return access;

    const privateKey = /^-----BEGIN PRIVATE KEY-----\s+([\s\S]+?)\s+-----END PRIVATE KEY-----$/
        .exec(pem.replace(/\\n/g, "\n").trim());
    const der = privateKey && decodeBase64(privateKey[1].replace(/\s/g, ""));
    if (!der) throw new Error("Invalid FCM private key");
    const key = await crypto.subtle.importKey("pkcs8", der, OAUTH_ALGORITHM, false, ["sign"]);
    const encode = (value) => base64url(utf8.encode(JSON.stringify(value)));
    const iat = Math.floor(now / 1000);
    const header = encode({ alg: "RS256", typ: "JWT" });
    const claims = encode({ iss: email, scope: SCOPE, aud: TOKEN_URL, iat, exp: iat + 3600 });
    const unsigned = `${header}.${claims}`;
    const signature = new Uint8Array(await crypto.subtle.sign(OAUTH_ALGORITHM.name, key, utf8.encode(unsigned)));
    const response = await fetch(TOKEN_URL, {
        method: "POST",
        headers: { "content-type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({ grant_type: JWT_GRANT, assertion: `${unsigned}.${base64url(signature)}` }),
        redirect: "manual",
        signal,
    });
    if (response.status !== 200) {
        await response.body?.cancel();
        throw new Error("FCM OAuth exchange failed");
    }
    const body = await readObject(response, MAX_REPLY_BYTES);
    if (typeof body?.access_token !== "string" || !/^[A-Za-z0-9._~+/-]+=*$/.test(body.access_token) ||
        typeof body.token_type !== "string" || body.token_type.toLowerCase() !== "bearer" ||
        !Number.isSafeInteger(body.expires_in) || body.expires_in <= 0) {
        throw new Error("Invalid FCM OAuth response");
    }
    const lifetime = body.expires_in * 1000;
    const refreshAt = now + Math.min(50 * 60_000, lifetime - Math.min(60_000, lifetime / 4));
    const result = { email, pem, bearer: body.access_token, refreshAt };
    access = result;
    return result;
}

export async function sendFcm(env, device, payload) {
    try {
        const { FCM_PROJECT_ID: project, FCM_CLIENT_EMAIL: email, FCM_PRIVATE_KEY: pem } = env;
        if (!project || !email || !pem) return "failed";

        // Bound the OAuth and send together, within the server's 10-second callback timeout.
        const signal = AbortSignal.timeout(8_000);
        const auth = await accessToken(email, pem, signal);
        const message = {
            token: device.token,
            android: { priority: payload.silent ? "NORMAL" : "HIGH", ttl: "3600s" },
        };
        if (payload.box) {
            message.data = { opencode: JSON.stringify({ v: 2, ref: device.ref, box: payload.box }) };
        }
        const response = await fetch(`https://fcm.googleapis.com/v1/projects/${encodeURIComponent(project)}/messages:send`, {
            method: "POST",
            headers: { authorization: `Bearer ${auth.bearer}`, "content-type": "application/json" },
            body: JSON.stringify({ message }),
            redirect: "manual",
            signal,
        });
        if (response.status !== 400 && response.status !== 404) {
            if (response.status === 401 && access === auth) access = undefined;
            await response.body?.cancel();
            return response.status === 200 ? "sent" : "failed";
        }

        const details = (await readObject(response, MAX_REPLY_BYTES))?.error?.details;
        if (!Array.isArray(details)) return "failed";
        const codes = details.filter((detail) => detail?.["@type"] === FCM_ERROR).map((detail) => detail.errorCode);
        if (response.status === 404 && codes.includes("UNREGISTERED")) return "gone";
        if (response.status === 400 && codes.includes("INVALID_ARGUMENT") &&
            !details.some((detail) => detail?.["@type"] === BAD_REQUEST)) return "gone";
        return "failed";
    } catch {
        // Provider errors can contain registration tokens and request bodies. Never emit them.
        return "failed";
    }
}
