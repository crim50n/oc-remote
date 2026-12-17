import { isRef, isToken, MAX_CAPABILITY_CHARS, seal, unseal } from "./capability.mjs";
import { base64, base64url, decodeBase64, readObject, TooLarge, utf8 } from "./codec.mjs";
import { sendFcm } from "./fcm.mjs";

const NOTIFY_PATH = "/v2/notify/";
const MAX_REGISTER_BODY = 1024;
const MAX_NOTIFY_BODY = 8192;
const MAX_BOX_BYTES = 2700;
const MIN_BOX_BYTES = 29; // 12-byte IV, nonempty ciphertext, 16-byte tag.

function json(status, body) {
    return Response.json(body, { status, headers: { "cache-control": "no-store" } });
}

const notFound = () => json(404, { error: "not_found" });
const invalid = () => json(400, { error: "invalid_request" });
const rateLimited = () => json(429, { error: "rate_limited" });
const nowSeconds = () => Math.floor(Date.now() / 1000);

async function deviceAllowed(limiter, route, token) {
    // FCM tokens are case-sensitive. Reissuing callbacks or changing refs does not reset a device's limit.
    const hash = await crypto.subtle.digest("SHA-256", utf8.encode(`${route}:${token}`));
    return (await limiter.limit({ key: base64url(new Uint8Array(hash)) })).success;
}

async function register(request, env, origin) {
    const body = await readObject(request, MAX_REGISTER_BODY);
    if (body?.environment !== "fcm" || !isToken(body.token) || !isRef(body.ref)) return invalid();
    if (!await deviceAllowed(env.REGISTER_LIMITER, "register", body.token)) return rateLimited();
    const { capability, expiresAt } = await seal(env, body.token, body.ref, nowSeconds());
    return json(200, { callbackURL: `${origin}${NOTIFY_PATH}${capability}`, expiresAt });
}

function parsePayload(body) {
    if (!body) return undefined;
    const fields = Object.keys(body);
    if (!fields.length) return { silent: false };
    if (fields.some((key) => key !== "box" && key !== "silent") ||
        (Object.hasOwn(body, "silent") && typeof body.silent !== "boolean")) return undefined;
    const box = body.box;
    if (typeof box !== "string" || box.length > Math.ceil(MAX_BOX_BYTES / 3) * 4) return undefined;
    const raw = decodeBase64(box);
    if (!raw || raw.length < MIN_BOX_BYTES || raw.length > MAX_BOX_BYTES || base64(raw) !== box) return undefined;
    return { box, silent: body.silent === true };
}

async function notify(request, env, sealed) {
    const device = await unseal(env, sealed, nowSeconds());
    if (!device) return notFound();
    if (device.expired) return json(410, { status: "expired" });
    const payload = parsePayload(await readObject(request, MAX_NOTIFY_BODY));
    if (!payload) return invalid();
    if (!await deviceAllowed(env.NOTIFY_LIMITER, "notify", device.token) ||
        !(await env.NOTIFY_BUDGET.limit({ key: "fcm" })).success) return rateLimited();
    const outcome = await sendFcm(env, device, payload);
    if (outcome === "sent") return json(202, { status: "sent" });
    if (outcome === "gone") return json(410, { status: "gone" });
    return json(502, { status: "failed" });
}

export default {
    async fetch(request, env) {
        const url = new URL(request.url);
        try {
            if (url.pathname === "/" && (request.method === "GET" || request.method === "HEAD")) {
                return new Response(request.method === "GET" ? "ok" : null, {
                    headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" },
                });
            }
            if (request.method !== "POST" || url.search) return notFound();
            if (url.protocol !== "https:") return invalid();
            if (url.pathname === "/v2/register") return await register(request, env, url.origin);
            if (url.pathname.startsWith(NOTIFY_PATH) && url.pathname.length <= NOTIFY_PATH.length + MAX_CAPABILITY_CHARS) {
                return await notify(request, env, url.pathname.slice(NOTIFY_PATH.length));
            }
            return notFound();
        } catch (error) {
            if (error instanceof TooLarge) return json(413, { error: "too_large" });
            return json(500, { error: "unavailable" });
        }
    },
};
