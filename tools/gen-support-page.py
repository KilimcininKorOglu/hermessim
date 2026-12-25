#!/usr/bin/env python3
# Generate the public support page (docs/index.html of the public repo) from profiles/support.json, so the page,
# the host app and the iPhone app always show the same table. The page alone also names how a phone is modified: those
# texts are in profiles/support.web.json. GPL-3.0-or-later.
#   tools/gen-support-page.py [out.html]
import json
import os
import sys
from typing import Any

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def profile(name: str) -> dict[str, Any]:
    with open(os.path.join(ROOT, "profiles", name), encoding="utf-8") as f:
        return json.load(f)


def only(rows: list[dict[str, Any]], what: object) -> dict[str, Any]:
    if len(rows) != 1:
        sys.exit(f"support page: {what} matches {len(rows)} rows of support.json")
    return rows[0]


def add_phone_texts(phones: list[dict[str, Any]], web: list[dict[str, Any]]) -> None:
    written = [p for p in phones if p.get("source") != "corpus"]
    for texts in web:
        for name in texts.pop("names"):
            only([p for p in written if f"{p['brand']} {p['name']}" == name], name).update(texts)


def with_web_texts(table: dict[str, Any], web: dict[str, Any]) -> dict[str, Any]:
    """The table with the page's own texts over it; a text that matches no row stops the page."""
    add_phone_texts(table["phones"], web["phones"])
    for texts in web["rules"]:
        makers = texts["manufacturers"]
        only([r for r in table["rules"] if r.get("manufacturers") == makers], makers).update(texts)
    for family, texts in web["families"].items():
        table["families"][family].update(texts)
    return table


table = with_web_texts(profile("support.json"), profile("support.web.json"))
out= sys.argv[1] if len(sys.argv) > 1 else os.path.join(ROOT, "public", "docs", "index.html")

PAGE = r"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>HermesSIM phones</title>
<meta name="description" content="Which Android phones work as a HermesSIM host: verified, expected and experimental models.">
<style>
:root { --bg:#f6f7f4; --card:#fff; --text:#1c1f1a; --muted:#5d6458; --line:#e3e6df; --accent:#5f8f2f;
  --verified:#2e7d32; --expected:#1565c0; --experimental:#b26a00; --not_yet:#5e35b1; --unsupported:#c62828; --unknown:#6b6b6b; }
@media (prefers-color-scheme: dark) { :root:not([data-theme="light"]) { --bg:#121411; --card:#1b1e19; --text:#e9ece5;
  --muted:#a2a99c; --line:#2c3128; --accent:#8db653; --verified:#66bb6a; --expected:#64b5f6; --experimental:#ffb74d; --not_yet:#9575cd;
  --unsupported:#ef5350; --unknown:#9e9e9e; } }
* { box-sizing: border-box; }
body { margin:0; background:var(--bg); color:var(--text); font:16px/1.5 -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; }
main { max-width: 860px; margin: 0 auto; padding: 28px 16px 48px; }
header { display:flex; align-items:center; gap:14px; flex-wrap:wrap; }
header h1 { margin:0; font-size:28px; }
.logo { width:44px; height:44px; flex:none; }
.lang { margin-left:auto; display:flex; gap:4px; }
.lang button { border:1px solid var(--line); background:var(--card); color:var(--text); border-radius:8px; padding:4px 10px; cursor:pointer; }
.lang button[aria-pressed="true"] { border-color:var(--accent); color:var(--accent); font-weight:600; }
p.lead { color:var(--muted); margin:10px 0 18px; }
input[type=search] { width:100%; padding:12px 14px; font-size:16px; border-radius:12px; border:1px solid var(--line);
  background:var(--card); color:var(--text); }
.legend { display:grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap:8px; margin:16px 0 8px; }
.legend div { background:var(--card); border:1px solid var(--line); border-radius:12px; padding:10px 12px; font-size:14px; color:var(--muted); }
h2 { font-size:18px; margin:26px 0 10px; }
.phone { background:var(--card); border:1px solid var(--line); border-radius:14px; padding:12px 14px; margin-bottom:8px; }
.phone .top { display:flex; align-items:baseline; gap:8px; flex-wrap:wrap; }
.phone .name { font-weight:600; }
.phone .meta { color:var(--muted); font-size:13px; }
.phone .note { font-size:14px; margin-top:4px; }
.badge { font-size:12px; font-weight:600; padding:2px 8px; border-radius:999px; margin-left:auto; white-space:nowrap; }
.rules li { margin-bottom:4px; }
.empty { color:var(--muted); }
footer { margin-top:32px; color:var(--muted); font-size:13px; }
a { color:var(--accent); }
</style>
</head>
<body>
<main>
  <header>
    <svg class="logo" aria-hidden="true" viewBox="0 0 512 512">
      <rect width="512" height="512" rx="112" fill="#22304A"/>
      <g stroke="#3B2A14" stroke-width="12" stroke-linejoin="round" stroke-linecap="round" fill="#FFC93C">
        <path d="M128 266 L150 130 L236 206 Z"/><path d="M384 266 L362 130 L276 206 Z"/>
        <ellipse cx="256" cy="281" rx="150" ry="118"/>
      </g>
      <path d="M154 232 L163 170 L206 208 Z M358 232 L349 170 L306 208 Z" fill="#F49CA6"/>
      <ellipse cx="200" cy="271" rx="17" ry="24" fill="#3B2A14"/><ellipse cx="312" cy="271" rx="17" ry="24" fill="#3B2A14"/>
      <circle cx="206" cy="262" r="6" fill="#fff"/><circle cx="318" cy="262" r="6" fill="#fff"/>
      <path d="M244 306 h24 l-12 13 z" fill="#F49CA6" stroke="#3B2A14" stroke-width="6" stroke-linejoin="round"/>
      <path d="M256 319 q-10 16 -28 8 M256 319 q10 16 28 8 M150 302 L92 292 M152 320 L94 328 M362 302 L420 292 M360 320 L418 328"
        fill="none" stroke="#3B2A14" stroke-width="7" stroke-linecap="round"/>
    </svg>
    <h1 data-t="title"></h1>
    <div class="lang" role="group" aria-label="Language">
      <button data-lang="en">English</button><button data-lang="tr">Türkçe</button>
    </div>
  </header>
  <p class="lead" data-t="lead"></p>
  <input type="search" id="q" autocomplete="off">
  <div class="legend" id="legend"></div>
  <div id="list"></div>
  <h2 data-t="rulesTitle"></h2>
  <ul class="rules" id="rules"></ul>
  <footer><span data-t="footer"></span> · <span id="updated"></span> ·
    <a href="https://github.com/KilimcininKorOglu/hermessim">GitHub</a></footer>
</main>
<script>
const DATA = __DATA__;
const T = {
  en: { title: "Which phones work with HermesSIM?",
    lead: "HermesSIM turns a spare rooted Android phone into a SIM box for your iPhone or Android phone. Every phone runs a short call test before call audio turns on; texts, call control and the hotspot work in Basic mode on most rootable Android 11+ phones.",
    search: "Search a model, e.g. A52 or Redmi Note 10",
    tiers: { verified: "Verified", expected: "Expected to work", experimental: "Experimental", not_yet: "Not yet", unsupported: "Not supported", unknown: "Not researched yet" },
    legend: { verified: "Measured by us on a live call.", expected: "Its own firmware matches a verified phone's audio family.",
              experimental: "Our audio family, not confirmed yet.", not_yet: "Audio family we can't drive yet: Basic mode only.",
              unsupported: "Can't be used as a host." },
    familiesTitle: "Audio families", famYes: "supported", famExp: "experimental", famNo: "not yet",
    corpus: n => `Search for your phone: ${n} additional models checked against their firmware are searchable here.`,
    oldAndroid: v => `Checked on Android ${v} firmware: the host needs Android 11 or newer.`,
    rulesTitle: "Never supported", none: "Not in the list yet: Basic mode should work; Qualcomm and MediaTek phones can also try the call test.",
    footer: "Same table as the HermesSIM apps", updated: "updated" },
  tr: { title: "HermesSIM hangi telefonlarla çalışır?",
    lead: "HermesSIM, root'lu yedek bir Android telefonu iPhone'unuz ya da Android telefonunuz için bir SIM kutusuna dönüştürür. Her telefonda arama sesi kısa bir arama testinden sonra açılır; root'lanabilen çoğu Android 11+ telefonda mesajlar, arama yönetimi ve hotspot Temel modda çalışır.",
    search: "Model arayın, ör. A52 veya Redmi Note 10",
    tiers: { verified: "Doğrulandı", expected: "Çalışması bekleniyor", experimental: "Deneysel", not_yet: "Henüz değil", unsupported: "Desteklenmiyor", unknown: "Henüz incelenmedi" },
    legend: { verified: "Canlı aramada bizim tarafımızdan ölçüldü.", expected: "Kendi yazılımı doğrulanmış bir telefonun ses ailesiyle uyuşuyor.",
              experimental: "Bizim ses ailemiz, henüz doğrulanmadı.", not_yet: "Henüz yönetemediğimiz ses ailesi: yalnızca Temel mod.",
              unsupported: "Ana cihaz olarak kullanılamaz." },
    familiesTitle: "Ses aileleri", famYes: "destekleniyor", famExp: "deneysel", famNo: "henüz değil",
    corpus: n => `Telefonunuzu arayın: yazılımına göre incelenen ${n} ek model burada aranabilir.`,
    oldAndroid: v => `Android ${v} yazılımında incelendi: ana cihaz için Android 11 veya daha yenisi gerekir.`,
    rulesTitle: "Hiçbir zaman desteklenmeyenler", none: "Henüz listede yok: Temel mod çalışmalı; Qualcomm ve MediaTek telefonlar arama testini de deneyebilir.",
    footer: "HermesSIM uygulamalarıyla aynı tablo", updated: "güncelleme" } };
const ORDER = ["verified", "expected", "experimental", "not_yet"];
let lang = (navigator.language || "en").toLowerCase().startsWith("tr") ? "tr" : "en";
const $ = s => document.querySelector(s);
const esc = s => String(s ?? "").replace(/[&<>"]/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
// The page is fully offline: every phone it knows is in DATA, so the search never
// calls an external index.
function search() {
  render();
}
function phoneHtml(t, tier, name, meta, note) {
  return `<div class="phone"><div class="top"><span class="name">${esc(name)}</span>
    <span class="meta">${esc(meta)}</span>
    <span class="badge" style="color:var(--${tier});border:1px solid var(--${tier})">${t.tiers[tier] || tier}</span></div>
    ${note ? `<div class="note">${esc(note)}</div>` : ""}</div>`;
}
function render() {
  const t = T[lang];
  document.documentElement.lang = lang;
  document.querySelectorAll("[data-t]").forEach(e => e.textContent = t[e.dataset.t]);
  document.querySelectorAll(".lang button").forEach(b => b.setAttribute("aria-pressed", b.dataset.lang === lang));
  $("#q").placeholder = t.search;
  $("#updated").textContent = t.updated + " " + DATA.updated;
  $("#legend").innerHTML = [...ORDER, "unsupported"].map(k =>
    `<div><b style="color:var(--${k})">${t.tiers[k]}</b><br>${t.legend[k]}</div>`).join("");
  const q = $("#q").value.trim().toLowerCase();
  // ~1400 phones come from firmware dumps (source "corpus"): shown when searched for, not listed up front
  const hit = p => q ? [p.brand, p.name, p.soc, ...p.models].join(" ").toLowerCase().includes(q) : p.source !== "corpus";
  let html = "";
  const fams = DATA.families || {};
  const famName = f => f && fams[f] ? (lang === "tr" ? (fams[f].name_tr || fams[f].name) : fams[f].name) : "";
  for (const tier of ORDER) {
    const phones = DATA.phones.filter(p => p.tier === tier && hit(p));
    if (!phones.length) continue;
    html += `<h2 style="color:var(--${tier})">${t.tiers[tier]}</h2>`;
    for (const p of phones)
      html += phoneHtml(t, tier, `${p.brand} ${p.name}`, [p.models.join(", "), p.soc, famName(p.family)].filter(Boolean).join(" · "),
                        lang === "tr" ? (p.note_tr || p.note) : p.note);
  }
  if (!q) html += `<p class="empty">${t.corpus(DATA.phones.filter(p => p.source === "corpus").length)}</p>`;
  // A family with a router no call has proven yet ("status": "experimental") isn't shown as supported
  const famState = f => !f.router ? ["not_yet", t.famNo] : f.status === "experimental" ? ["experimental", t.famExp] : ["verified", t.famYes];
  html += `<h2>${t.familiesTitle}</h2>` + Object.values(fams).map(f => `<div class="phone"><div class="top"><span class="name">${esc(lang === "tr" ? (f.name_tr || f.name) : f.name)}</span>
    <span class="badge" style="color:var(--${famState(f)[0]});border:1px solid var(--${famState(f)[0]})">${famState(f)[1]}</span></div>
    <div class="note">${esc(lang === "tr" ? (f.about_tr || f.about) : f.about)}</div></div>`).join("");
  $("#list").innerHTML = html || `<p class="empty">${t.none}</p>`;
  $("#rules").innerHTML = DATA.rules.map(r => `<li>${esc(lang === "tr" ? (r.reason_tr || r.reason) : r.reason)}</li>`).join("");
}
document.querySelectorAll(".lang button").forEach(b => b.onclick = () => { lang = b.dataset.lang; render(); });
$("#q").oninput = search;
render();
</script>
</body>
</html>
"""

os.makedirs(os.path.dirname(out), exist_ok=True)
with open(out, "w", encoding="utf-8") as f:
    f.write(PAGE.replace("__DATA__", json.dumps(table, ensure_ascii=False)))
print("support page:", out)
