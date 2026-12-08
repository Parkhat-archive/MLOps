// End-to-end test of the Android app on an emulator (run by .github/workflows/android-apk.yml).
// Drives the app's web view with Playwright and the system screens (file picker, settings) with adb.
// Writes report.txt (PASS/FAIL per check) and screenshots of failures into ./out.
const { _android: android } = require("playwright-core");
const fs = require("fs");
const PKG = "com.parkhat.voicereader";
const OUT = "out";
fs.mkdirSync(OUT, { recursive: true });
const lines = [];
let device, page, n = 0;
const pageErrors = [];
const log = (s) => { lines.push(s); console.log(s); fs.writeFileSync(`${OUT}/report.txt`, lines.join("\n") + "\n"); };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function shot(name) { try { await device.screenshot({ path: `${OUT}/${String(++n).padStart(2, "0")}-${name.replace(/[^\wа-яё]+/gi, "_").slice(0, 50)}.png` }); } catch {} }
let reconnects = 0;
async function connect() {
  const wv = await device.webView({ pkg: PKG }, { timeout: 60000 });
  page = await wv.page();
  page.on("pageerror", (e) => pageErrors.push(e.message));
  page.on("console", (m) => { if (m.type() === "error") pageErrors.push("console: " + m.text()); });
  page.on("response", (r) => { if (r.status() >= 400) pageErrors.push(`HTTP ${r.status()} ${r.url()}`); });
  page.setDefaultTimeout(15000);
}
async function freshApp() {
  await sh(`am force-stop ${PKG}`); await sleep(1000);
  await sh(`am start -W -n ${PKG}/.MainActivity`);
  await connect(); await page.waitForSelector("#libraryView, #readerView, #projectView");
  await until(() => page.evaluate(() => !!window.__appReady), 20000);
}
async function ensurePage() {
  let alive = false;
  try { alive = page && !page.isClosed() && await page.evaluate(() => 1) === 1; } catch {}
  if (!alive) { reconnects++; log(`  (связь с окном приложения потеряна — перезапуск №${reconnects})`); await freshApp(); }
}
async function check(name, fn) {
  const t0 = Date.now();
  try {
    await ensurePage();
    const info = await fn();
    log(`PASS ${name}${info ? " — " + info : ""} (${((Date.now() - t0) / 1000).toFixed(1)} с)`);
  } catch (e) {
    log(`FAIL ${name} — ${String(e && e.message || e).split("\n")[0].slice(0, 300)}`);
    await shot("FAIL-" + name);
  }
}
const sh = async (cmd) => (await device.shell(cmd)).toString();
const focus = async () => (await sh("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'")).trim().split("\n")[0];
const ensureApp = async () => {
  if (!(await focus()).includes(PKG)) { await sh(`am start -n ${PKG}/.MainActivity`); await sleep(1500); }
};
const back = async () => { await sh("input keyevent 4"); await sleep(1000); };
const status = () => page.textContent("#status");
const until = async (fn, ms = 15000, step = 300) => { const end = Date.now() + ms; let v; while (Date.now() < end) { v = await fn(); if (v) return v; await sleep(step); } throw new Error("не дождался"); };
const ctxt = (sel) => page.$eval(sel, (e) => e.id === "play" ? (e.dataset.state === "playing" ? "⏸" : "▶") : e.textContent);
const curIdx = () => page.$eval(".cur", (e) => +e.dataset.i).catch(() => -1);
const nowView = () => page.evaluate(() => ["libraryView", "projectView", "readerView", "settingsView"].find((id) => !document.getElementById(id).hidden));

// Tap a node on the current screen whose text (or description) contains `text`, using uiautomator dump.
async function tapText(text, ms = 15000) {
  const end = Date.now() + ms;
  const matches = (v) => text instanceof RegExp ? text.test(v) : v.includes(text);
  while (Date.now() < end) {
    const xml = await sh("uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml");
    let rowFallback = null, badge = null; const texts = [];
    for (const nd of xml.split("<node ").slice(1)) {
      const t = (nd.match(/ text="([^"]*)"/) || [])[1] || "", d = (nd.match(/content-desc="([^"]*)"/) || [])[1] || "";
      const b = nd.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/);
      if (!b) continue;
      if (t) texts.push({ t, x1: +b[1], y1: +b[2], x2: +b[3], y2: +b[4] });
      if (/^(Preview|Предпросмотр)/i.test(d)) {                 // the file's preview icon: remember its row
        if (matches(d) && !badge) badge = { x1: +b[1], y1: +b[2], x2: +b[3], y2: +b[4] };
        if (matches(d) && !rowFallback) {
          const w = +b[3] - +b[1], h = +b[4] - +b[2], grid = w > 100 && h > 100;   // grid: big thumbnail, title below; list: small icon, title right
          rowFallback = grid ? { x: (+b[1] + +b[3]) >> 1, y: +b[4] + 20, what: d + " (сетка)" } : { x: +b[3] + 150, y: (+b[2] + +b[4]) >> 1, what: d };
        }
        continue;
      }
      if (matches(t) || matches(d)) {
        log(`  (нажимаю «${t || d}» в ${b[0]})`);
        await sh(`input tap ${(+b[1] + +b[3]) >> 1} ${(+b[2] + +b[4]) >> 1}`); return true;
      }
    }
    if (badge && Date.now() > end - ms + 4000) {             // grid cell: the file's (shortened) title is the nearest text above its badge
      const cx = (badge.x1 + badge.x2) >> 1;
      const near = texts.filter((n) => !/^[\d.,]+\s*(B|kB|KB|MB|GB|байт|КБ|МБ)$|^\d{1,2}[:.]\d{2}|^(Today|Yesterday|Сегодня|Вчера)|^\w{3} \d{1,2}$/.test(n.t)).filter((n) => typeof text !== "string" || n.t.toLowerCase().startsWith(text.toLowerCase().slice(0, 6))).filter((n) => n.x1 - 60 <= cx && cx <= n.x2 + 60 && n.y2 <= badge.y2 + 5 && badge.y1 - n.y2 < 200)
        .sort((a, b) => (badge.y1 - a.y2) - (badge.y1 - b.y2))[0];
      if (near) { log(`  (нажимаю название над значком файла: «${near.t}»)`); await sh(`input tap ${(near.x1 + near.x2) >> 1} ${(near.y1 + near.y2) >> 1}`); return true; }
      log(`  (тексты на экране: ${texts.map((n) => n.t + "@" + n.x1 + "," + n.y1).join(" | ").slice(0, 600)})`);
    }
    if (rowFallback && Date.now() > end - ms + 4000) { log(`  (нажимаю строку файла слева от «${rowFallback.what}»: ${rowFallback.x},${rowFallback.y})`); await sh(`input tap ${rowFallback.x} ${rowFallback.y}`); return true; }
    await sleep(700);
  }
  return false;
}
async function pickInDocumentsUi(fileText) {
  // the system file picker: tap the file by its name; if it isn't listed, open "Downloads" first
  await tapText(/^(List view|Список|Вид списком)$/, 1500);   // full names are visible only in the list view
  if (!(await tapText(fileText, 8000))) {
    await tapText(/Show roots|Показать корневые/, 3000);
    await tapText(/^(Downloads|Загрузки)$/, 4000);
    await tapText(/^(List view|Список|Вид списком)$/, 1500);
    if (!(await tapText(fileText, 8000))) {
      const f = await focus(); await shot("picker-" + fileText);
      for (let k = 0; k < 3 && (await focus()).includes("documentsui"); k++) await back();
      throw new Error(`файл «${fileText}» не найден в окне выбора; фокус: ${f}`);
    }
  }
  await sleep(1500);
}

(async () => {
  [device] = await android.devices();
  if (!device) throw new Error("нет устройства");
  log(`Устройство: ${device.model()} · Android ${(await sh("getprop ro.build.version.release")).trim()} · ${new Date().toISOString()}`);
  for (const p of ["android.permission.POST_NOTIFICATIONS", "android.permission.RECORD_AUDIO"]) await sh(`pm grant ${PKG} ${p}`).catch(() => {});
  // test files in Downloads
  const chapter = Array.from({ length: 40 }, (_, i) => `Это тестовое предложение номер ${i + 1}.`).join(" ");
  await device.push(Buffer.from("# Тестовая глава\n\n" + chapter + "\n"), "/sdcard/Download/test-chapter.txt");
  const backup = { app: "voice-reader", format: 2, at: new Date().toISOString(),
    projects: [{ id: "p:restored", name: "Восстановленный проект", created: Date.now() }],
    docs: [{ id: "local:restored1", name: "Восстановленная глава", source: "local", path: "", sha: "", repo: "", project: "p:restored", isMd: true, text: "# Глава\n\nВосстановленный текст. Второе предложение.\n", dirty: false, updated: Date.now() }],
    versions: [{ docId: "local:restored1", text: "# Глава\n\nВосстановленный текст.\n", at: Date.now() - 1000, label: "исходный текст" }] };
  await device.push(Buffer.from(JSON.stringify(backup)), "/sdcard/Download/voice-reader-backup-test.json");
  for (const f of ["kniga-test.pdf", "kniga-test.epub"]) {
    await device.push(fs.readFileSync(__dirname + "/fixtures/" + f), "/sdcard/Download/" + f);
    await sh(`am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/${f}`).catch(() => {});
  }
  await sh("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/test-chapter.txt").catch(() => {});
  await sh("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/voice-reader-backup-test.json").catch(() => {});

  await sh(`am start -W -n ${PKG}/.MainActivity`);
  await connect();

  await check("Приложение открылось, главное меню видно", async () => { await page.waitForSelector("#libraryView:not([hidden])"); return await page.title(); });
  await check("Скрипт приложения загрузился полностью (кнопки подключены)", async () => { const v = await page.evaluate(() => window.__appReady); if (!v) throw new Error("скрипт упал при запуске — кнопки не работают"); return "версия " + v; });
  await check("Внутри приложения нет предупреждения про встроенный браузер", async () => { if (!(await page.$eval("#webviewWarn", (e) => e.hidden))) throw new Error("предупреждение видно"); });
  await check("Нативный плагин подключён", async () => { if (!(await page.evaluate(() => !!(window.Capacitor && window.Capacitor.isNativePlatform && window.Capacitor.isNativePlatform())))) throw new Error("Capacitor не найден"); });

  // ---------- settings ----------
  await check("⚙ Настройки открываются", async () => { await page.click("#settingsBtn"); await until(async () => (await nowView()) === "settingsView"); });
  await check("Голоса Android в списке", async () => {
    const opts = await until(async () => { const o = await page.$$eval("#voice option", (x) => x.map((e) => e.value + " = " + e.textContent)); return o.some((v) => v.startsWith("android:")) && o; }, 25000);
    return opts.filter((v) => v.startsWith("android:")).slice(0, 4).join(" | ");
  });
  await check("Блок «фон на телефоне» показан", async () => { await until(() => page.$eval("#nativeBox", (e) => !e.hidden)); return await ctxt("#nativeState"); });
  for (const [id, what] of [["#nBattery", "батарея"], ["#nAutostart", "автозапуск"], ["#nTts", "голоса Android"]]) {
    await check(`Кнопка «${what}» открывает системный экран`, async () => {
      await page.click(id); await sleep(2500);
      const f = await focus();
      if (f.includes(PKG + "/")) throw new Error("системный экран не открылся: " + f);
      await back(); await ensureApp(); return f.replace(/.*\{|\}.*/g, "").slice(0, 120);
    });
  }
  await check("Ссылка «github.com → Fine-grained token» открывается в браузере", async () => {
    await page.click("a[href*='personal-access-tokens']"); await sleep(3000);
    const f = await focus(); if (f.includes(PKG + "/")) throw new Error("ссылка не открылась: " + f);
    await back(); await ensureApp(); return f.slice(0, 120);
  });
  await check("📋 Скопировать журнал", async () => { await page.click("#plogCopy"); await sleep(500); const t = await ctxt("#plogCopy"); if (!/Скопировано/.test(t)) throw new Error(t); return t; });
  await check("Ползунок скорости", async () => { await page.$eval("#rate", (e) => { e.value = "1.2"; e.dispatchEvent(new Event("input")); }); return await ctxt("#rateVal"); });
  await check("Настройки: ← Назад", async () => { await page.click("#settingsBack"); await until(async () => (await nowView()) === "libraryView"); });

  // ---------- projects ----------
  await check("Создать проект", async () => { await page.fill("#newProjectName", "Тест"); await page.click("#newProject"); await until(async () => (await nowView()) === "projectView"); return await ctxt("#projTitle"); });
  await check("Вставить текст и открыть", async () => {
    await page.click("#pasteBtn"); await page.fill("#pasteName", "Глава для теста"); await page.fill("#input", chapter); await page.click("#load");
    await until(async () => (await nowView()) === "readerView"); return (await page.$$("#reader span.s")).length + " предложений";
  });

  // ---------- reading with the Android voice ----------
  let androidVoice = "";
  await check("Выбран голос Android", async () => { androidVoice = await page.inputValue("#voice"); if (!androidVoice.startsWith("android:")) { await page.selectOption("#voice", { index: 0 }); androidVoice = await page.inputValue("#voice"); } if (!androidVoice.startsWith("android:")) throw new Error(androidVoice); return androidVoice; });
  await check("▶ Читать — служба читает, подсветка двигается", async () => {
    await page.click("#reader span.s[data-i='0']");
    await until(async () => (await curIdx()) >= 2, 60000, 500);
    return `предложение ${(await curIdx()) + 1}; ${await ctxt("#bgMode")}`;
  });
  await check("Уведомление «чтение» показано", async () => { const d = await sh("dumpsys notification --noredact"); if (!d.includes(PKG)) throw new Error("нет уведомления"); });
  await check("Фоновая служба запущена", async () => { const d = await sh(`dumpsys activity services ${PKG}`); if (!/ReaderService/.test(d)) throw new Error("служба не найдена"); return /isForeground=true/.test(d) ? "foreground" : "?"; });
  await check("Чтение продолжается в другом приложении (Домой, 20 с)", async () => {
    const before = await curIdx(); await sh("input keyevent 3"); await sleep(20000);
    const d = await sh(`dumpsys activity services ${PKG}`); await ensureApp(); await sleep(1500);
    const after = await curIdx(); if (!(after > before)) throw new Error(`не продвинулось: ${before} → ${after}; служба: ${/ReaderService/.test(d)}`);
    return `${before + 1} → ${after + 1}`;
  });
  await check("Чтение продолжается при выключенном экране (20 с)", async () => {
    const before = await curIdx(); await sh("input keyevent 26"); await sleep(20000);
    await sh("input keyevent 224"); await sleep(800); await sh("wm dismiss-keyguard"); await sleep(800); await ensureApp(); await sleep(1500);
    const after = await curIdx(); if (!(after > before)) throw new Error(`не продвинулось: ${before} → ${after}`);
    return `${before + 1} → ${after + 1}`;
  });
  await check("Пауза из уведомления / наушников", async () => {
    await sh("cmd media_session dispatch pause"); await sleep(1500);
    const t = await ctxt("#play"); const a = await curIdx(); await sleep(3000); const b = await curIdx();
    if (t !== "▶" || a !== b) throw new Error(`кнопка ${t}, ${a} → ${b}`);
  });
  await check("Продолжить из уведомления / наушников", async () => {
    const a = await curIdx(); await sh("cmd media_session dispatch play"); await until(async () => (await curIdx()) > a, 30000, 500);
  });
  await check("⏸ Пауза в приложении", async () => { await page.click("#play"); await sleep(1500); const a = await curIdx(); await sleep(3000); if ((await curIdx()) !== a) throw new Error("продолжает читать"); if ((await ctxt("#play")) !== "▶") throw new Error("кнопка не переключилась"); });
  await check("⏭ Вперёд", async () => { const a = await curIdx(); await page.click("#nextBtn"); await sleep(500); if ((await curIdx()) !== a + 1) throw new Error(`${a} → ${await curIdx()}`); });
  await check("⏮ Назад", async () => { const a = await curIdx(); await page.click("#prevBtn"); await sleep(500); if ((await curIdx()) !== a - 1) throw new Error(`${a} → ${await curIdx()}`); });

  // ---------- editing ----------
  await check("⌨ Текст: изменить предложение", async () => {
    await page.click("#reader span.s[data-i='3']"); await sleep(400); await page.click("#play").catch(() => {}); await sleep(400);
    if ((await ctxt("#play")) === "⏸") await page.click("#play");
    await page.click("#typeDock"); await page.fill("#typed", "Изменённое предложение для теста.");
    const covered = await page.evaluate(() => { const b = document.getElementById("typedGo").getBoundingClientRect(); const el = document.elementFromPoint(b.left + b.width / 2, b.top + b.height / 2); return el && el.id !== "typedGo" ? (el.id || el.className || el.tagName) : ""; });
    if (covered) throw new Error("кнопку «Применить» закрывает: " + covered);
    await page.click("#typedGo"); await sleep(500);
    const t = await page.$eval("#reader span.s[data-i='3']", (e) => e.textContent); if (!/Изменённое/.test(t)) throw new Error(t); return await status();
  });
  await check("⌨ Текст: новый абзац", async () => {
    await page.click("#typeDock"); await page.selectOption("#typedMode", "para"); await page.fill("#typed", "Новый абзац из теста."); await page.click("#typedGo"); await sleep(500);
    if ((await ctxt("#play")) === "⏸") await page.click("#play");
    return await status();
  });
  await check("⌨ Текст: заметка", async () => { await page.click("#typeDock"); await page.selectOption("#typedMode", "note"); await page.fill("#typed", "проверить"); await page.click("#typedGo"); await sleep(500); if ((await ctxt("#play")) === "⏸") await page.click("#play"); if (!(await page.$("#reader span.n"))) throw new Error("значок заметки не появился"); });
  await check("🚩 Флажок", async () => { await page.click("#flag"); await sleep(300); if (!(await page.$("#reader span.s.flag"))) throw new Error("флажок не появился"); });
  await check("🎤 Правка (распознавание речи)", async () => {
    await page.click("#mic"); await sleep(4000); const s1 = await status();
    await page.click("#mic").catch(() => {}); await sleep(2500); const s2 = await status();
    if (!s1 && !s2) throw new Error("никакой реакции");
    return `${s1} → ${s2}`;
  });
  await check("↶ Отменить", async () => { const t = await status(); await page.click("#undo"); await sleep(300); return await status(); });
  await check("💾 Сохранить версию", async () => { await page.click("#save"); await sleep(800); const t = await status(); if (!/Версия сохранена|Изменений/.test(t)) throw new Error(t); return t; });
  await check("⋯ → Заметки и флажки", async () => { await page.click("#moreBtn"); await page.click("#notesBtn"); await until(() => page.$eval("#notesPanel", (e) => !e.hidden)); return (await page.$$("#notesPanel .item")).length + " шт."; });
  await check("⋯ → Версии", async () => { await page.click("#moreBtn"); await page.click("#versionsBtn"); await until(() => page.$eval("#versionsPanel", (e) => !e.hidden)); return (await page.$$("#versionsPanel .item")).length + " версий"; });
  await check("⋯ → Как пользоваться", async () => { await page.click("#moreBtn"); await page.click("#helpBtn"); await until(() => page.$eval("#helpPanel", (e) => !e.hidden)); });
  await check("⋯ → Скачать файл → папка «Загрузки»", async () => {
    await page.click("#moreBtn"); await page.click("#download"); await sleep(2000);
    const ls = await sh("ls /sdcard/Download"); if (!/Глава.{0,2}для.{0,2}теста/.test(ls)) throw new Error("нет файла; статус: " + (await status()) + "; Загрузки: " + ls.replace(/\n/g, ", "));
    return await status();
  });
  await check("🔆 Не гасить экран", async () => { await page.click("#awakeBtn"); await sleep(800); const p = await page.getAttribute("#awakeBtn", "aria-pressed"); const d = await sh("dumpsys window | grep -i -c KEEP_SCREEN_ON"); if (p !== "true") throw new Error("кнопка не включилась"); await page.click("#awakeBtn"); return `флаг в системе: ${d.trim()}`; });
  await check("← Назад из чтения в проект", async () => { await page.click("#back"); await until(async () => (await nowView()) === "projectView"); });

  // ---------- project screen ----------
  await check("← Назад из чтения в проект (2)", async () => { if ((await nowView()) === "readerView") await page.click("#back"); await until(async () => (await nowView()) === "projectView"); });
  await check("✎ Переименовать файл", async () => { await page.click("#projFiles .item button[aria-label^='Переименовать']"); await page.fill("#projFiles input", "Переименованный"); await page.press("#projFiles input", "Enter"); await sleep(500); return (await page.$$eval("#projFiles .entry .t", (x) => x.map((e) => e.textContent))).join(", "); });
  await check("Проект: ⋯ → переименовать", async () => { await page.click("#projMoreBtn"); await page.click("#projRename"); await page.fill("#projNameInput", "Тест 2"); await page.click("#projRenameOk"); await sleep(400); return await ctxt("#projTitle"); });
  await check("Проект: ← Меню", async () => { await page.click("#projBack"); await until(async () => (await nowView()) === "libraryView"); });
  await check("Кнопка «Проект из папки» скрыта в приложении", async () => { if (!(await page.$eval("#importFolder", (e) => e.hidden))) throw new Error("видна"); });
  await check("Продолжить (карточка в меню)", async () => { await page.click("#continueBtn"); await until(async () => (await nowView()) === "readerView"); await page.click("#back"); await sleep(500); if ((await nowView()) === "projectView") await page.click("#projBack"); await until(async () => (await nowView()) === "libraryView"); });
  await check("Подключить GitHub → настройки", async () => { await page.click("#cloudSetup"); await until(async () => (await nowView()) === "settingsView"); await page.click("#settingsBack"); await until(async () => (await nowView()) === "libraryView"); });
  await check("Резервная копия → «Загрузки»", async () => {
    await page.evaluate(() => document.querySelector("#projects").closest(".card").querySelector("details").open = true);
    await page.click("#backup"); await sleep(2000);
    const ls = await sh("ls /sdcard/Download"); if (!/voice-reader-backup-20/.test(ls)) throw new Error("нет файла копии: " + ls.replace(/\n/g, ", "));
    return await ctxt("#libMsg");
  });
  await check("Перезапуск: данные на месте", async () => { await freshApp(); await page.waitForSelector("#projects .entry", { timeout: 20000 }); return (await page.$$eval("#projects .entry .t", (x) => x.map((e) => e.textContent))).join(", "); });

  // ---------- files through the system picker (each checked after a full restart) ----------
  // after a file was picked: wait until the app has opened or added it (or reported an error)
  const awaitImport = async (label) => {
    await sleep(1500); await shot("after-pick-" + label);
    try { await ensurePage(); } catch {}
    let state = "";
    try {
      state = await until(async () => {
        const v = await nowView();
        const pm = await page.textContent("#projMsg").catch(() => "") || "";
        const lm = await page.textContent("#libMsg").catch(() => "") || "";
        if (v === "readerView") return "открыт: " + await ctxt("#docTitle");
        if (/Добавлено|добавлено глав|импортировано|Не удалось/.test(pm + lm)) return (pm || lm).slice(0, 160);
        return "";
      }, 40000, 700);
    } catch { state = "не дождался: экран " + (await nowView().catch(() => "?")) + " · " + ((await page.textContent("#projMsg").catch(() => "")) || ""); }
    log(`  (${label}: ${state})`);
    await sleep(1500);                     // let the phone storage write finish
    return state;
  };
  const projectFiles = async (name) => {
    await page.click(`#projects .entry:has-text("${name}")`); await until(async () => (await nowView()) === "projectView");
    const f = await page.$$eval("#projFiles .entry .t", (x) => x.map((e) => e.textContent)); await page.click("#projBack"); await until(async () => (await nowView()) === "libraryView"); return f;
  };
  await check("⬆ Восстановить из копии через системный выбор", async () => {
    await page.evaluate(() => document.querySelector("#projects").closest(".card").querySelector("details").open = true);
    await page.click("#restoreBtn"); await sleep(2500);
    await pickInDocumentsUi("voice-reader-backup-test.json"); await awaitImport("backup");
    await freshApp();
    if (!(await page.$$eval("#projects .entry", (x) => x.some((e) => /Восстановленный проект/.test(e.textContent))))) throw new Error("после выбора копии проект не появился");
    return (await projectFiles("Восстановленный проект")).join(", ");
  });
  await check("📄 Файлы с телефона: добавить .txt в проект через системный выбор", async () => {
    await page.click('#projects .entry:has-text("Тест 2")'); await until(async () => (await nowView()) === "projectView");
    await page.click("#openFile"); await sleep(2500);
    await pickInDocumentsUi("test-chapter.txt"); await awaitImport("txt");
    await freshApp();
    const f = await projectFiles("Тест 2"); if (!f.some((x) => /test-chapter/.test(x))) throw new Error("файла нет в проекте: " + f.join(", "));
    return f.join(", ");
  });
  await check("📕 PDF: открыть через системный выбор", async () => {
    await page.click('#projects .entry:has-text("Тест 2")'); await until(async () => (await nowView()) === "projectView");
    await page.click("#openFile"); await sleep(2500);
    await pickInDocumentsUi("kniga-test.pdf"); await awaitImport("pdf");
    await freshApp();
    const f = await projectFiles("Тест 2"); if (!f.some((x) => /kniga-test/.test(x))) throw new Error("PDF не добавлен: " + f.join(", ") + " · " + (await ctxt("#libMsg")));
    return f.join(", ");
  });
  await check("📗 EPUB: главы книги через системный выбор", async () => {
    await page.click('#projects .entry:has-text("Тест 2")'); await until(async () => (await nowView()) === "projectView");
    await page.click("#openFile"); await sleep(2500);
    await pickInDocumentsUi("kniga-test.epub"); await awaitImport("epub");
    await freshApp();
    const f = await projectFiles("Тест 2"); if (!f.some((x) => /Вокзал/.test(x))) throw new Error("главы не добавлены: " + f.join(", "));
    return f.filter((x) => /^\d\d\./.test(x)).join(", ");
  });
  await check("🗂 Проект из файлов через системный выбор", async () => {
    if ((await nowView()) !== "libraryView") await freshApp();
    await page.fill("#newProjectName", "Из файлов"); await page.click("#importFiles"); await sleep(2500);
    await pickInDocumentsUi("test-chapter.txt"); await awaitImport("files-project");
    await freshApp();
    if (!(await page.$$eval("#projects .entry", (x) => x.some((e) => /Из файлов/.test(e.textContent))))) throw new Error("проект не создан");
    return (await projectFiles("Из файлов")).join(", ");
  });
  // ---------- on-device model (llama.cpp): smallest model so the emulator can download and run it ----------
  await check("🧠 Локальная модель: скачать 0.5B", async () => {
    await freshApp();
    await page.click("#settingsBtn"); await sleep(500);
    if (await page.$eval("#provider option[value=local]", (e) => e.hidden)) throw new Error("пункт «локальная модель» скрыт");
    await page.selectOption("#provider", "local"); await sleep(300);
    await page.selectOption("#localModel", "qwen2.5-0.5b-instruct-q4_k_m.gguf"); await sleep(800);
    if (await page.$eval("#llmTest", (e) => e.hidden)) {
      await page.click("#llmGet");
      await until(async () => !(await page.$eval("#llmTest", (e) => e.hidden)) || /Загрузка:|Ошибка/.test(await ctxt("#llmMsg")), 600000, 3000);
    }
    const m = await ctxt("#llmMsg");
    if (!/Скачана/.test(m)) throw new Error(m);
    return m;
  });
  await check("🧠 Локальная модель: правка «замени вечером на утром»", async () => {
    await page.click("#llmTest");
    await until(async () => /→|Ошибка/.test(await ctxt("#llmMsg")), 300000, 2000);
    const m = await ctxt("#llmMsg");
    if (!/→ «[^»]*[Уу]тром/.test(m)) throw new Error(m);
    return m;
  });
  await check("🧠 Локальная модель: голосовая правка в тексте", async () => {
    await page.click("#settingsBack"); await sleep(300);
    await page.fill("#newProjectName", "ИИ"); await page.click("#newProject"); await sleep(500);
    await page.click("#pasteBtn"); await page.fill("#input", "Первое. Вечером мы пошли в парк. Третье."); await page.click("#load"); await sleep(800);
    await page.click('#reader span.s[data-i="1"]'); await sleep(300);
    await page.click("#typeDock"); await page.selectOption("#typedMode", "ai");
    await page.fill("#typed", "замени вечером на утром"); await page.click("#typedGo");
    await until(async () => /Исправлено|Ошибка|отказ/.test(await status()), 300000, 2000);
    const t = await page.$eval('#reader span.s[data-i="1"]', (e) => e.textContent);
    if (!/[Уу]тром/.test(t)) throw new Error(t + " · " + (await status()));
    await page.evaluate(() => { const p = document.getElementById("provider"); p.value = "none"; p.dispatchEvent(new Event("change")); });
    return t;
  });
  await check("Журнал приложения (последние записи)", async () => (await page.evaluate(() => JSON.parse(localStorage.getItem("plog") || "[]").slice(-12).join(" | "))));
  log(pageErrors.length ? `FAIL Ошибки JavaScript: ${pageErrors.slice(0, 10).join(" || ")}` : "PASS Ошибок JavaScript нет");
  await shot("final");
  const fails = lines.filter((l) => l.startsWith("FAIL")).length;
  log(`ИТОГО: ${lines.filter((l) => l.startsWith("PASS")).length} PASS, ${fails} FAIL`);
  await device.close();
  process.exit(0);
})().catch(async (e) => { log("FAIL Тест прервался: " + (e && e.stack || e)); await shot("crash"); process.exit(0); });
