import { base64, base64url, decodeBase64, decodeObject, utf8 } from "./codec.mjs";

const VERSION = 0x03;
const AAD = utf8.encode("opencode-notify-route-v2");
const IV_BYTES = 12;
const TAG_BYTES = 16;
const TTL_SECONDS = 30 * 24 * 60 * 60;

export const MAX_CAPABILITY_CHARS = 1024;
export const isToken = (value) => typeof value === "string" && /^[A-Za-z0-9_:-]{100,512}$/.test(value);
export const isRef = (value) => typeof value === "string" && /^[A-Za-z0-9-]{1,64}$/.test(value);

// Keep only the current and previous imported operator keys in isolate memory.
const keys = new Map();

function sealKey(secret) {
    const encoded = typeof secret === "string" && secret.trim();
    if (!encoded) throw new Error("Missing seal key");
    const cached = keys.get(encoded);
    if (cached) return cached;

    const raw = decodeBase64(encoded);
    if (raw?.length !== 32 || base64(raw) !== encoded) throw new Error("Invalid seal key");
    const key = crypto.subtle.importKey("raw", raw, "AES-GCM", false, ["encrypt", "decrypt"]);
    if (keys.size >= 2) keys.clear();
    keys.set(encoded, key);
    return key;
}

function gcm(iv) {
    return { name: "AES-GCM", iv, additionalData: AAD, tagLength: TAG_BYTES * 8 };
}

export async function seal(env, token, ref, now) {
    const expires = now + TTL_SECONDS;
    const iv = crypto.getRandomValues(new Uint8Array(IV_BYTES));
    const plaintext = utf8.encode(JSON.stringify({ v: 2, t: token, e: "fcm", r: ref, x: expires }));
    const encrypted = new Uint8Array(await crypto.subtle.encrypt(gcm(iv), await sealKey(env.SEAL_KEY), plaintext));
    const capability = new Uint8Array(1 + iv.length + encrypted.length);
    capability[0] = VERSION;
    capability.set(iv, 1);
    capability.set(encrypted, 1 + iv.length);
    return { capability: base64url(capability), expiresAt: new Date(expires * 1000).toISOString() };
}

export async function unseal(env, value, now) {
    if (value.length > MAX_CAPABILITY_CHARS || !/^[A-Za-z0-9_-]+$/.test(value)) return undefined;
    const bytes = decodeBase64(value.replace(/-/g, "+").replace(/_/g, "/"));
    if (!bytes || bytes[0] !== VERSION || bytes.length <= 1 + IV_BYTES + TAG_BYTES || base64url(bytes) !== value) {
        return undefined;
    }

    const iv = bytes.subarray(1, 1 + IV_BYTES);
    const encrypted = bytes.subarray(1 + IV_BYTES);
    for (const secret of env.SEAL_KEY_PREVIOUS ? [env.SEAL_KEY, env.SEAL_KEY_PREVIOUS] : [env.SEAL_KEY]) {
        const key = await sealKey(secret);
        let plaintext;
        try {
            plaintext = new Uint8Array(await crypto.subtle.decrypt(gcm(iv), key, encrypted));
        } catch {
            continue;
        }
        const fields = decodeObject(plaintext);
        if (fields?.v !== 2 || fields.e !== "fcm" || !isToken(fields.t) || !isRef(fields.r) || !Number.isSafeInteger(fields.x)) {
            return undefined;
        }
        if (fields.x <= now) return { expired: true };
        return { token: fields.t, ref: fields.r };
    }
    return undefined;
}
