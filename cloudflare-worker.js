const enc = new TextEncoder();
const hex = (buf) =>
  [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, "0")).join("");
const sha256 = async (str) =>
  hex(await crypto.subtle.digest("SHA-256", enc.encode(str)));
const hmac = async (key, msg) =>
  crypto.subtle.sign(
    "HMAC",
    await crypto.subtle.importKey(
      "raw",
      typeof key === "string" ? enc.encode(key) : key,
      { name: "HMAC", hash: "SHA-256" },
      false,
      ["sign"],
    ),
    enc.encode(msg),
  );

export default {
  async fetch(request, env) {
    if (request.method !== "GET") return new Response("Method Not Allowed", { status: 405 });
    const rawKey = new URL(request.url).searchParams.get("key")?.replace(/^\/+/, "");
    if (!rawKey || rawKey.includes("..")) return new Response("Invalid key", { status: 400 });

    const now = new Date();
    const amzDate = now.toISOString().replace(/[:-]|\.\d{3}/g, "");
    const day = amzDate.slice(0, 8);
    const host = `${env.R2_ACCOUNT_ID}.r2.cloudflarestorage.com`;
    const scope = `${day}/auto/s3/aws4_request`;
    const encodedKey = rawKey.split("/").map(encodeURIComponent).join("/");
    const query = `X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=${encodeURIComponent(`${env.R2_ACCESS_KEY_ID}/${scope}`)}&X-Amz-Date=${amzDate}&X-Amz-Expires=300&X-Amz-SignedHeaders=host`;
    const canonical = `GET\n/${env.R2_BUCKET}/${encodedKey}\n${query}\nhost:${host}\n\nhost\nUNSIGNED-PAYLOAD`;

    const kSigning = await [day, "auto", "s3", "aws4_request"].reduce(
      async (k, step) => hmac(await k, step),
      Promise.resolve(`AWS4${env.R2_SECRET_ACCESS_KEY}`),
    );
    const signature = hex(
      await hmac(kSigning, `AWS4-HMAC-SHA256\n${amzDate}\n${scope}\n${await sha256(canonical)}`),
    );

    return Response.json({
      url: `https://${host}/${env.R2_BUCKET}/${encodedKey}?${query}&X-Amz-Signature=${signature}`,
      expiresIn: 300,
    });
  },
};
