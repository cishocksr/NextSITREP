// Runs inside Next. Synthetic login details arrive only on stdin. No response bodies are logged.
const fs = require("node:fs");
async function smoke() {
  const fixture = JSON.parse(fs.readFileSync(0, "utf8"));
  if (!fixture.email || !fixture.password || !fixture.externalId || !fixture.notes) throw Error();
  const cookies = new Map();
  async function request(path, status, body) {
    const headers = { Cookie: Array.from(cookies, ([k,v]) => k + "=" + v).join("; ") };
    if (body) {
      headers["Content-Type"] = "application/json";
      headers["X-XSRF-TOKEN"] = cookies.get("XSRF-TOKEN");
    }
    const result = await fetch("http://127.0.0.1:3000/api/v1/" + path, {
      headers, method: body ? "POST" : "GET", body: body && JSON.stringify(body),
      redirect: "error", signal: AbortSignal.timeout(6000),
    });
    if (result.status !== status) throw Error();
    for (const cookie of result.headers.getSetCookie()) {
      const pair = cookie.split(";")[0];
      cookies.set(pair.slice(0, pair.indexOf("=")), pair.slice(pair.indexOf("=") + 1));
    }
    return result;
  }
  await request("auth/csrf", 204);
  await request("auth/login", 200, {email: fixture.email, password: fixture.password});
  const saved = await (await request("resources/saved", 200)).json();
  if (!saved.some(row => row.externalId === fixture.externalId && row.notes === fixture.notes)) throw Error();
}
smoke().catch(() => process.exit(1));
