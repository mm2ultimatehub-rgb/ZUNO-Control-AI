import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
import type { IncomingMessage, ServerResponse } from "node:http";

type OAuthClient = {
  clientId: string;
  clientName: string;
  redirectUris: string[];
  grantTypes: string[];
  responseTypes: string[];
};
type AuthCode = {
  clientId: string;
  redirectUri: string;
  challenge: string;
  resource: string;
  scope: string;
  expiresAt: number;
};
type AccessGrant = {
  clientId: string;
  resource: string;
  scope: string;
  expiresAt: number;
  refreshHash: string;
};

const MAX_REGISTERED_CLIENTS = 500;
const LOGIN_WINDOW_MS = 15 * 60 * 1000;
const MAX_LOGIN_ATTEMPTS = 5;
const CODE_TTL_MS = 5 * 60 * 1000;
const ACCESS_TTL_SECONDS = 60 * 60;
const REFRESH_TTL_MS = 30 * 24 * 60 * 60 * 1000;
const SCOPE = "zuno:control";

type RefreshGrant = Omit<AccessGrant, "refreshHash">;

async function oauthStore<T = unknown>(
  action: "get" | "put" | "take" | "delete" | "count",
  namespace: string,
  key = "",
  value?: unknown,
  expiresAt?: number
): Promise<T | null> {
  const url = process.env.SUPABASE_URL;
  const apiKey = process.env.SUPABASE_ANON_KEY;
  const secret = process.env.MCP_OAUTH_STORE_SECRET;
  if (!url || !apiKey || !secret) {
    throw new Error("Durable OAuth storage is not configured. Set SUPABASE_URL, SUPABASE_ANON_KEY and MCP_OAUTH_STORE_SECRET.");
  }
  const response = await fetch(url.replace(/\/$/, "") + "/rest/v1/rpc/zuno_oauth_state", {
    method: "POST",
    headers: {
      apikey: apiKey,
      authorization: "Bearer " + apiKey,
      "content-type": "application/json"
    },
    body: JSON.stringify({
      p_secret: secret,
      p_action: action,
      p_namespace: namespace,
      p_key: key,
      p_value: value ?? null,
      p_expires_at: expiresAt ? new Date(expiresAt).toISOString() : null
    }),
    signal: AbortSignal.timeout(8000)
  });
  if (!response.ok) {
    const detail = (await response.text()).slice(0, 240);
    throw new Error("OAuth storage request failed (" + response.status + "): " + detail);
  }
  return await response.json() as T;
}

function getState<T>(namespace: string, key: string): Promise<T | null> {
  return oauthStore<T>("get", namespace, key);
}
function putState(namespace: string, key: string, value: unknown, expiresAt?: number): Promise<unknown> {
  return oauthStore("put", namespace, key, value, expiresAt);
}
function takeState<T>(namespace: string, key: string): Promise<T | null> {
  return oauthStore<T>("take", namespace, key);
}
function deleteState(namespace: string, key: string): Promise<unknown> {
  return oauthStore("delete", namespace, key);
}
function countState(namespace: string): Promise<number> {
  return oauthStore<{ count: number }>("count", namespace).then((result) => Number(result?.count ?? 0));
}


function baseUrl(): string {
  const configured = process.env.MCP_PUBLIC_BASE_URL ?? process.env.RENDER_EXTERNAL_URL ??
    (process.env.RENDER_EXTERNAL_HOSTNAME ? "https://" + process.env.RENDER_EXTERNAL_HOSTNAME : "");
  if (!configured) throw new Error("MCP_PUBLIC_BASE_URL must be configured for OAuth.");
  const parsed = new URL(configured);
  if (parsed.protocol !== "https:" && parsed.hostname !== "localhost" && parsed.hostname !== "127.0.0.1") {
    throw new Error("OAuth requires HTTPS outside localhost.");
  }
  return parsed.origin;
}

function json(res: ServerResponse, status: number, body: unknown): void {
  res.writeHead(status, { "content-type": "application/json", "cache-control": "no-store", pragma: "no-cache" });
  res.end(JSON.stringify(body));
}

function randomToken(bytes = 32): string {
  return randomBytes(bytes).toString("base64url");
}

function hash(value: string): string {
  return createHash("sha256").update(value).digest("base64url");
}

function safeEqual(a: string, b: string): boolean {
  const left = Buffer.from(a);
  const right = Buffer.from(b);
  return left.length === right.length && timingSafeEqual(left, right);
}

function validRedirectUri(value: string): boolean {
  try {
    const url = new URL(value);
    return url.protocol === "https:" ||
      (url.protocol === "http:" && (url.hostname === "localhost" || url.hostname === "127.0.0.1" || url.hostname === "[::1]"));
  } catch {
    return false;
  }
}

function parseForm(req: IncomingMessage): Promise<URLSearchParams> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    let size = 0;
    req.on("data", (chunk: Buffer) => {
      size += chunk.length;
      if (size > 64 * 1024) {
        reject(new Error("REQUEST_TOO_LARGE"));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => resolve(new URLSearchParams(Buffer.concat(chunks).toString("utf8"))));
    req.on("error", reject);
  });
}

function escapeHtml(value: string): string {
  return value.replace(/[&<>"']/g, (char) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"
  })[char] ?? char);
}

async function authParams(input: URLSearchParams): Promise<{
  clientId: string; redirectUri: string; challenge: string; state: string; resource: string; scope: string;
} | null> {
  const clientId = input.get("client_id") ?? "";
  const redirectUri = input.get("redirect_uri") ?? "";
  const challenge = input.get("code_challenge") ?? "";
  const state = input.get("state") ?? "";
  const resource = input.get("resource") ?? "";
  const scope = input.get("scope") ?? SCOPE;
  const client = await getState<OAuthClient>("clients", clientId);
  if (!client || !client.redirectUris.includes(redirectUri) || !validRedirectUri(redirectUri)) return null;
  if (input.get("response_type") !== "code" || input.get("code_challenge_method") !== "S256") return null;
  if (!/^[A-Za-z0-9_-]{43,128}$/.test(challenge) || state.length < 8 || state.length > 512) return null;
  if (resource !== baseUrl() + "/mcp" || scope !== SCOPE) return null;
  return { clientId, redirectUri, challenge, state, resource, scope };
}

async function htmlPage(params: URLSearchParams, error = ""): Promise<string> {
  const client = await getState<OAuthClient>("clients", params.get("client_id") ?? "");
  const clientName = client?.clientName ?? "MCP client";
  const hidden = ["client_id", "redirect_uri", "response_type", "code_challenge", "code_challenge_method", "state", "resource", "scope"]
    .map((key) => '<input type="hidden" name="' + key + '" value="' + escapeHtml(params.get(key) ?? "") + '">')
    .join("");
  return `<!doctype html><html lang="tr"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
  <title>ZUNO Control AI · Yetkilendirme</title><style>
  *{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;background:#0b1214;color:#e6f2f2;font:16px system-ui;padding:20px}
  main{width:min(100%,420px);background:#111d20;border:1px solid #294044;border-radius:22px;padding:28px}
  h1{font-size:24px;margin:0 0 8px}p{color:#a8bcbc;line-height:1.5}label{display:block;margin:16px 0 6px;font-size:14px}
  input{width:100%;padding:13px;border:1px solid #365256;border-radius:12px;background:#0b1214;color:#e6f2f2;font:inherit}
  button{width:100%;margin-top:22px;padding:14px;border:0;border-radius:14px;background:#a3f0f0;color:#102022;font-weight:700;font:inherit}
  .error{color:#ff9b9b}.scope{padding:12px;border-radius:12px;background:#1b2c2e}
  </style><main><h1>ZUNO Control AI</h1><p><strong>${escapeHtml(clientName)}</strong>, Android cihazındaki ZUNO araçlarına erişmek istiyor. İzin vermeden önce istemci adını kontrol et.</p>
  <div class="scope"><strong>İstenen izin: Cihaz kontrolü</strong><p>Bu izin ekran okuma, uygulama açma, dokunma, kaydırma ve metin yazma araçlarını kapsar. İşlemleri yalnızca senin bağlı Android cihazında yapar.</p></div>
  ${error ? '<p class="error">' + escapeHtml(error) + '</p>' : ""}
  <form method="post" action="/oauth/authorize">${hidden}
  <label for="username">Kullanıcı adı</label><input id="username" name="username" autocomplete="username" required>
  <label for="password">OAuth erişim parolası</label><input id="password" name="password" type="password" autocomplete="current-password" required>
  <button name="approve" value="yes" type="submit">ZUNO'ya izin ver</button></form>
  <p>Bu parola Android cihaz anahtarı veya Claude anahtarı değildir.</p></main></html>`;
}

export function oauthDiscovery(path: string): unknown | null {
  const origin = baseUrl();
  if (path === "/.well-known/oauth-protected-resource/mcp" || path === "/.well-known/oauth-protected-resource") {
    return {
      resource: origin + "/mcp",
      authorization_servers: [origin],
      bearer_methods_supported: ["header"],
      scopes_supported: [SCOPE],
      resource_documentation: "https://github.com/mm2ultimatehub-rgb/ZUNO-Control-AI"
    };
  }
  if (path === "/.well-known/oauth-authorization-server") {
    return {
      issuer: origin,
      authorization_endpoint: origin + "/oauth/authorize",
      token_endpoint: origin + "/oauth/token",
      registration_endpoint: origin + "/oauth/register",
      response_types_supported: ["code"],
      response_modes_supported: ["query"],
      grant_types_supported: ["authorization_code", "refresh_token"],
      code_challenge_methods_supported: ["S256"],
      token_endpoint_auth_methods_supported: ["none"],
      scopes_supported: [SCOPE],
      client_id_metadata_document_supported: false,
      authorization_response_iss_parameter_supported: true
    };
  }
  return null;
}

export async function isOAuthAccessToken(token: string, resource: string): Promise<boolean> {
  const tokenHash = hash(token);
  const grant = await getState<AccessGrant>("access", tokenHash);
  if (!grant) return false;
  if (grant.expiresAt <= Date.now() || grant.resource !== resource || grant.scope !== SCOPE) {
    await deleteState("access", tokenHash);
    return false;
  }
  return true;
}

export async function handleOAuthRequest(req: IncomingMessage, res: ServerResponse, path: string): Promise<boolean> {
  const isOAuthPath = path.startsWith("/oauth/") || path.startsWith("/.well-known/oauth-");
  if (!isOAuthPath) return false;
  const origin = baseUrl();
  if (req.method === "GET" && (path === "/.well-known/oauth-protected-resource/mcp" ||
      path === "/.well-known/oauth-protected-resource" || path === "/.well-known/oauth-authorization-server")) {
    const metadata = oauthDiscovery(path);
    if (metadata) json(res, 200, metadata);
    return true;
  }

  if (path === "/oauth/register" && req.method === "POST") {
    let body: Record<string, unknown>;
    try {
      const chunks: Buffer[] = [];
      for await (const chunk of req) chunks.push(Buffer.from(chunk));
      if (Buffer.concat(chunks).length > 32 * 1024) throw new Error("REQUEST_TOO_LARGE");
      body = JSON.parse(Buffer.concat(chunks).toString("utf8")) as Record<string, unknown>;
    } catch {
      json(res, 400, { error: "invalid_client_metadata" });
      return true;
    }
    if (await countState("clients") >= MAX_REGISTERED_CLIENTS) {
      json(res, 429, { error: "registration_limit_reached" });
      return true;
    }
    const redirects = body.redirect_uris;
    if (!Array.isArray(redirects) || redirects.length < 1 || redirects.length > 10 ||
        !redirects.every((uri) => typeof uri === "string" && validRedirectUri(uri))) {
      json(res, 400, { error: "invalid_redirect_uri" });
      return true;
    }
    if (body.token_endpoint_auth_method && body.token_endpoint_auth_method !== "none") {
      json(res, 400, { error: "invalid_client_metadata" });
      return true;
    }
    const clientId = origin + "/oauth/client/" + randomToken(18);
    const client: OAuthClient = {
      clientId,
      clientName: typeof body.client_name === "string" ? body.client_name.slice(0, 120) : "MCP client",
      redirectUris: redirects as string[],
      grantTypes: ["authorization_code", "refresh_token"],
      responseTypes: ["code"]
    };
    await putState("clients", clientId, client);
    json(res, 201, {
      client_id: clientId,
      client_name: client.clientName,
      redirect_uris: client.redirectUris,
      grant_types: client.grantTypes,
      response_types: client.responseTypes,
      token_endpoint_auth_method: "none"
    });
    return true;
  }

  if (path === "/oauth/authorize" && req.method === "GET") {
    const params = new URLSearchParams(new URL(req.url ?? "/", origin).search);
    if (!await authParams(params)) {
      json(res, 400, { error: "invalid_request", error_description: "Invalid client, redirect URI, PKCE or resource." });
      return true;
    }
    res.writeHead(200, { "content-type": "text/html; charset=utf-8", "cache-control": "no-store" });
    res.end(await htmlPage(params));
    return true;
  }

  if (path === "/oauth/authorize" && req.method === "POST") {
    let form: URLSearchParams;
    try { form = await parseForm(req); } catch {
      json(res, 400, { error: "invalid_request" });
      return true;
    }
    const params = await authParams(form);
    if (!params) {
      json(res, 400, { error: "invalid_request", error_description: "Authorization request validation failed." });
      return true;
    }
    const expectedUser = process.env.MCP_OAUTH_USERNAME ?? "zuno";
    const expectedPassword = process.env.MCP_OAUTH_PASSWORD ?? "";
    const suppliedUser = form.get("username") ?? "";
    const suppliedPassword = form.get("password") ?? "";
    const remoteAddress = req.socket.remoteAddress ?? "unknown";
    const now = Date.now();
    const attempt = await getState<{ count: number; resetAt: number }>("login", remoteAddress);
    if (attempt && attempt.resetAt > now && attempt.count >= MAX_LOGIN_ATTEMPTS) {
      res.writeHead(429, { "content-type": "text/html; charset=utf-8", "cache-control": "no-store", "retry-after": String(Math.ceil((attempt.resetAt - now) / 1000)) });
      res.end(await htmlPage(form, "Çok fazla başarısız deneme. Bir süre sonra tekrar dene."));
      return true;
    }
    if (expectedPassword.length < 16 || !safeEqual(suppliedUser, expectedUser) ||
        !safeEqual(suppliedPassword, expectedPassword) || form.get("approve") !== "yes") {
      const current = attempt && attempt.resetAt > now ? attempt : { count: 0, resetAt: now + LOGIN_WINDOW_MS };
      await putState("login", remoteAddress, { count: current.count + 1, resetAt: current.resetAt }, current.resetAt);
      res.writeHead(401, { "content-type": "text/html; charset=utf-8", "cache-control": "no-store" });
      res.end(await htmlPage(form, "Giriş başarısız veya yetkilendirme yapılandırılmamış."));
      return true;
    }
    await deleteState("login", remoteAddress);
    const code = randomToken(32);
    await putState("codes", hash(code), { ...params, expiresAt: Date.now() + CODE_TTL_MS }, Date.now() + CODE_TTL_MS);
    const redirect = new URL(params.redirectUri);
    redirect.searchParams.set("code", code);
    redirect.searchParams.set("state", params.state);
    redirect.searchParams.set("iss", origin);
    res.writeHead(302, { location: redirect.toString(), "cache-control": "no-store" });
    res.end();
    return true;
  }

  if (path === "/oauth/token" && req.method === "POST") {
    let form: URLSearchParams;
    try { form = await parseForm(req); } catch {
      json(res, 400, { error: "invalid_request" });
      return true;
    }
    if (form.get("client_id") === null || form.get("client_secret")) {
      json(res, 400, { error: "invalid_client" });
      return true;
    }
    const client = await getState<OAuthClient>("clients", form.get("client_id") ?? "");
    if (!client) {
      json(res, 400, { error: "invalid_client" });
      return true;
    }
    if (form.get("grant_type") === "authorization_code") {
      const code = form.get("code") ?? "";
      const stored = await takeState<AuthCode>("codes", hash(code));
      const verifier = form.get("code_verifier") ?? "";
      const redirectUri = form.get("redirect_uri") ?? "";
      const challenge = /^[A-Za-z0-9._~-]{43,128}$/.test(verifier) ? createHash("sha256").update(verifier).digest("base64url") : "";
      if (!stored || stored.expiresAt <= Date.now() || stored.clientId !== client.clientId ||
          stored.redirectUri !== redirectUri || stored.challenge !== challenge || stored.resource !== form.get("resource")) {
        json(res, 400, { error: "invalid_grant" });
        return true;
      }
      const accessToken = randomToken();
      const refreshToken = randomToken();
      const grant = { clientId: client.clientId, resource: stored.resource, scope: stored.scope, expiresAt: Date.now() + ACCESS_TTL_SECONDS * 1000 };
      await putState("access", hash(accessToken), { ...grant, refreshHash: hash(refreshToken) }, grant.expiresAt);
      await putState("refresh", hash(refreshToken), { ...grant, expiresAt: Date.now() + REFRESH_TTL_MS }, Date.now() + REFRESH_TTL_MS);
      json(res, 200, {
        access_token: accessToken,
        token_type: "Bearer",
        expires_in: ACCESS_TTL_SECONDS,
        refresh_token: refreshToken,
        scope: stored.scope
      });
      return true;
    }
    if (form.get("grant_type") === "refresh_token") {
      const oldToken = form.get("refresh_token") ?? "";
      const oldHash = hash(oldToken);
      const grant = await takeState<RefreshGrant>("refresh", oldHash);
      if (!grant || grant.expiresAt <= Date.now() || grant.clientId !== client.clientId ||
          grant.resource !== form.get("resource")) {
        json(res, 400, { error: "invalid_grant" });
        return true;
      }
      const accessToken = randomToken();
      const refreshToken = randomToken();
      const nextGrant = { ...grant, expiresAt: Date.now() + ACCESS_TTL_SECONDS * 1000 };
      await putState("access", hash(accessToken), { ...nextGrant, refreshHash: hash(refreshToken) }, nextGrant.expiresAt);
      await putState("refresh", hash(refreshToken), { ...nextGrant, expiresAt: Date.now() + REFRESH_TTL_MS }, Date.now() + REFRESH_TTL_MS);
      json(res, 200, {
        access_token: accessToken,
        token_type: "Bearer",
        expires_in: ACCESS_TTL_SECONDS,
        refresh_token: refreshToken,
        scope: grant.scope
      });
      return true;
    }
    json(res, 400, { error: "unsupported_grant_type" });
    return true;
  }
  return false;
}
