export const utf8 = new TextEncoder();
const decoder = new TextDecoder("utf-8", { fatal: true });

export function base64(bytes) {
    let binary = "";
    for (const byte of bytes) binary += String.fromCharCode(byte);
    return btoa(binary);
}

export function base64url(bytes) {
    return base64(bytes).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export function decodeBase64(value) {
    try {
        return Uint8Array.from(atob(value), (char) => char.charCodeAt(0));
    } catch {
        return undefined;
    }
}

export function decodeObject(bytes) {
    try {
        const value = JSON.parse(decoder.decode(bytes));
        if (value !== null && typeof value === "object" && !Array.isArray(value)) return value;
    } catch {
        // Do not surface potentially sensitive input in decoder errors.
    }
    return undefined;
}

export class TooLarge extends Error {}

export async function readObject(message, limit) {
    if (Number(message.headers.get("content-length")) > limit) {
        // A declared oversized body need not be consumed.
        void message.body?.cancel().catch(() => {});
        throw new TooLarge();
    }
    if (!message.body) return undefined;

    const bytes = new Uint8Array(limit);
    const reader = message.body.getReader();
    let size = 0;
    try {
        for (;;) {
            const { done, value } = await reader.read();
            if (done) return decodeObject(bytes.subarray(0, size));
            if (value.byteLength > limit - size) {
                void reader.cancel().catch(() => {});
                throw new TooLarge();
            }
            bytes.set(value, size);
            size += value.byteLength;
        }
    } finally {
        reader.releaseLock();
    }
}
