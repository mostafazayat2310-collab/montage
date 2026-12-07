const puppeteer = require("puppeteer");
const fs = require("fs");
const path = require("path");

const ASSETS_DIR = path.resolve(__dirname, "..", "public");

const REQUIRED_ASSETS = [
  { query: "football celebration stadium photo", filename: "football-1.jpg" },
  { query: "sports match scoreboard graphic", filename: "football-2.png" },
];

async function downloadAssets(assets) {
  fs.mkdirSync(ASSETS_DIR, { recursive: true });
  const browser = await puppeteer.launch({
    headless: true,
    args: ["--no-sandbox", "--disable-setuid-sandbox"],
  });
  const page = await browser.newPage();
  await page.setUserAgent(
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
  );

  for (const asset of assets) {
    const destPath = path.join(ASSETS_DIR, asset.filename);
    console.log(`Searching: "${asset.query}"...`);
    try {
      const searchUrl = `https://www.bing.com/images/search?q=${encodeURIComponent(asset.query)}&form=HDRSC2`;
      await page.goto(searchUrl, { waitUntil: "domcontentloaded", timeout: 30000 });
      await page.waitForSelector("a.iusc, img.mimg", { timeout: 10000 }).catch(() => {});

      const urls = await page.evaluate(() => {
        const list = [];
        document.querySelectorAll("a.iusc").forEach((a) => {
          try {
            const meta = JSON.parse(a.getAttribute("m") || "{}");
            if (meta.murl && meta.murl.startsWith("http")) list.push(meta.murl);
            if (meta.turl && meta.turl.startsWith("http")) list.push(meta.turl);
          } catch {}
        });
        document.querySelectorAll("img.mimg").forEach((img) => {
          const src = img.src || img.getAttribute("data-src") || "";
          if (src.startsWith("http")) list.push(src);
        });
        return Array.from(new Set(list));
      });

      let saved = false;
      for (const imgUrl of urls.slice(0, 6)) {
        try {
          const res = await page.goto(imgUrl, { timeout: 15000 });
          if (res && res.ok()) {
            const buffer = await res.buffer();
            if (buffer && buffer.length > 1000) {
              fs.writeFileSync(destPath, buffer);
              console.log(`[Saved] ${asset.filename} (${buffer.length} bytes)`);
              saved = true;
              break;
            }
          }
        } catch {
          // Try next URL
        }
      }

      if (!saved) {
        console.warn(`[Warning] Could not download image for "${asset.query}"`);
      }
    } catch (err) {
      console.error(`[Error] ${asset.filename}:`, err.message);
    }
  }

  await browser.close();
}

downloadAssets(REQUIRED_ASSETS);
