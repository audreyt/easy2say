const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");
const { test } = require("node:test");
const { runInNewContext } = require("node:vm");

const pages = ["privacy.html", "support.html"];

function inlineScript(page) {
  const html = readFileSync(join(__dirname, "../../docs", page), "utf8");
  const blocks = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)].map((match) => match[1]);
  assert.ok(blocks.length > 0, `${page} has no inline detection script`);
  return { html, source: blocks[blocks.length - 1] };
}

function runSubpage(page, languages, storedLang = null) {
  const { source } = inlineScript(page);
  const storage = new Map();
  if (storedLang !== null) storage.set("v2s-home-lang", storedLang);

  // Minimal stand-in for <main>: eyebrow, h1, English paragraphs,
  // one zh-Hant summary, then the nav paragraph.
  const children = [
    { tag: "p", lang: null, id: "eyebrow" },
    { tag: "h1", lang: null, id: "h1" },
    { tag: "p", lang: null, id: "en-1" },
    { tag: "p", lang: null, id: "en-2" },
    { tag: "p", lang: "zh-Hant", id: "zh" },
    { tag: "p", lang: null, id: "nav" },
  ];
  for (const node of children) {
    node.after = (moved) => {
      children.splice(children.indexOf(moved), 1);
      children.splice(children.indexOf(node) + 1, 0, moved);
    };
  }

  const document = {
    documentElement: { lang: "en" },
    querySelector: (selector) => {
      assert.equal(selector, "main h1");
      return children.find((node) => node.tag === "h1");
    },
    querySelectorAll: (selector) => {
      assert.equal(selector, 'main p[lang="zh-Hant"]');
      return children.filter((node) => node.tag === "p" && node.lang === "zh-Hant");
    },
  };

  runInNewContext(source, {
    document,
    navigator: { language: languages[0], languages },
    localStorage: {
      getItem: (key) => storage.get(key) ?? null,
      setItem: (key, value) => storage.set(key, value),
    },
  });

  return { document, order: children.map((node) => node.id) };
}

for (const page of pages) {
  test(`${page} shows the zh-Hant summary first when zh-TW is preferred`, () => {
    const { document, order } = runSubpage(page, ["zh-TW", "en-US"]);
    assert.equal(document.documentElement.lang, "zh-TW");
    assert.deepEqual(order.slice(0, 3), ["eyebrow", "h1", "zh"]);
  });

  test(`${page} keeps English first when English is preferred`, () => {
    const { document, order } = runSubpage(page, ["en-US", "zh-TW"]);
    assert.equal(document.documentElement.lang, "en");
    assert.deepEqual(order.slice(0, 3), ["eyebrow", "h1", "en-1"]);
  });

  test(`${page} honors the stored language from the home page`, () => {
    const zh = runSubpage(page, ["en-US"], "zh");
    assert.equal(zh.document.documentElement.lang, "zh-TW");
    assert.deepEqual(zh.order.slice(0, 3), ["eyebrow", "h1", "zh"]);

    const en = runSubpage(page, ["zh-TW"], "en");
    assert.equal(en.document.documentElement.lang, "en");
    assert.deepEqual(en.order.slice(0, 3), ["eyebrow", "h1", "en-1"]);
  });

  test(`${page} keeps a zh-Hant summary paragraph`, () => {
    const { html } = inlineScript(page);
    assert.match(html, /<p lang="zh-Hant">[^<]*[\u4e00-\u9fff]/);
  });
}
