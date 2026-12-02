import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";

test("login and video controls have associated labels, and history selection uses a native button", async () => {
  const vite = await createServer({
    optimizeDeps: { noDiscovery: true, include: [] },
    server: { middlewareMode: true, ws: false, watch: null },
  });

  async function render(component, props) {
    const { default: Component } = await vite.ssrLoadModule("/src/components/" + component + ".tsx");
    return renderToStaticMarkup(createElement(Component, props));
  }

  function hasLabels(markup, controls) {
    for (const [field, label] of controls) {
      const input = new RegExp("<(?:input|select)\\b[^>]*id=\"([^\"]+)\"[^>]*name=\"" + field + "\"").exec(markup);
      assert.ok(input, "missing control " + field);
      assert.match(markup, new RegExp("<label\\b[^>]*for=\"" + input[1] + "\"[^>]*>" + label + "</label>"));
    }
  }

  try {
    hasLabels(await render("LoginPage", { loading: false, error: null, onLogin: async () => {} }),
      [["username", "用户名"], ["password", "密码"]]);
    hasLabels(await render("VideoInput", { loading: false, authenticated: true, onSubmit() {}, onLoginClick() {} }),
      [["video-url", "视频链接"], ["target-language", "翻译为目标语言"]]);
    const history = await render("TaskHistoryRow", { task: { task_id: "fixture", stage: "partial" },
      selected: true, action: null, actionsDisabled: false, onSelect() {}, onRetry() {}, onDelete() {} });
    assert.match(history, /<button type="button" aria-current="true"[^>]*>.*fixture.*<\/button>/);
    assert.match(history, /aria-label="重试任务 fixture"/);
    assert.match(history, /aria-label="删除任务 fixture"/);
  } finally {
    await vite.close();
  }
});

test("the viewport allows browser zoom", async () => {
  const index = await readFile(new URL("../index.html", import.meta.url), "utf8");
  const viewport = /<meta\s+name="viewport"[^>]*>/.exec(index)?.[0];
  assert.ok(viewport);
  assert.doesNotMatch(viewport, /user-scalable\s*=\s*no|maximum-scale|minimum-scale/i);
});
