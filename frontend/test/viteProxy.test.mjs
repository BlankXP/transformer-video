import assert from "node:assert/strict";
import { createServer as createHttpServer } from "node:http";
import test from "node:test";
import { createServer } from "vite";

test("Vite forwards a same-origin login with matching Host and Origin", async () => {
  const upstream = createHttpServer((request, response) => {
    const expectedOrigin = "http://" + request.headers.host;
    response.statusCode = request.method === "POST" && request.url === "/api/auth/login"
      && request.headers.origin === expectedOrigin ? 200 : 403;
    response.end();
  });
  await new Promise(resolve => upstream.listen(0, "127.0.0.1", resolve));

  const previousTarget = process.env.VITE_DEV_PROXY;
  process.env.VITE_DEV_PROXY = "http://127.0.0.1:" + upstream.address().port;
  let vite;
  try {
    vite = await createServer({
      optimizeDeps: { noDiscovery: true, include: [] },
      server: { host: "127.0.0.1", watch: null, ws: false },
    });
    await vite.listen();
    const origin = "http://127.0.0.1:" + vite.httpServer.address().port;
    const response = await fetch(origin + "/api/auth/login", {
      method: "POST",
      headers: { origin, "content-type": "application/json" },
      body: "{}",
    });
    assert.equal(response.status, 200);
  } finally {
    if (vite) await vite.close();
    await new Promise(resolve => upstream.close(resolve));
    if (previousTarget === undefined) delete process.env.VITE_DEV_PROXY;
    else process.env.VITE_DEV_PROXY = previousTarget;
  }
});
