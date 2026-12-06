// Regenerates the vendored Protomaps basemap flavor styles served for PMTiles layers
// (?style=<flavor>). Bump @protomaps/basemaps in package.json, then:
//   npm ci && npm run generate
// The cache replaces the "protomaps" source's tiles and the glyphs/sprite URLs at serve time.
// Sprites (sprites/v4) are downloaded into sprites/ and served from the jar.
import { mkdir, writeFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { layers, namedFlavor } from "@protomaps/basemaps";

const FLAVORS = ["light", "dark", "white", "grayscale", "black"];
// Sprites are bundled too, so the flavors draw their icons without fetching anything.
const SPRITE_BASE = "https://protomaps.github.io/basemaps-assets/sprites/v4";
const LANG = "en";
const here = dirname(fileURLToPath(import.meta.url));
const out = resolve(here, "../../src/main/resources/protomaps");
const version = createRequire(import.meta.url)("@protomaps/basemaps/package.json").version;

await mkdir(out, { recursive: true });
for (const flavor of FLAVORS) {
  const style = {
    version: 8,
    name: `Protomaps ${flavor}`,
    sources: {
      protomaps: {
        type: "vector",
        attribution:
          '<a href="https://github.com/protomaps/basemaps">Protomaps</a> © <a href="https://osm.org/copyright">OpenStreetMap</a>',
        tiles: ["{tiles}"],
      },
    },
    glyphs: "https://protomaps.github.io/basemaps-assets/fonts/{fontstack}/{range}.pbf",
    sprite: `https://protomaps.github.io/basemaps-assets/sprites/v4/${flavor}`,
    layers: layers("protomaps", namedFlavor(flavor), { lang: LANG }),
  };
  await writeFile(resolve(out, `${flavor}.json`), JSON.stringify(style) + "\n");
}
const sprites = resolve(out, "sprites");
await mkdir(sprites, { recursive: true });
for (const flavor of FLAVORS) {
  for (const name of [flavor, `${flavor}@2x`]) {
    for (const ext of ["json", "png"]) {
      const url = `${SPRITE_BASE}/${name}.${ext}`;
      const resp = await fetch(url);
      if (!resp.ok) throw new Error(`HTTP ${resp.status} for ${url}`);
      await writeFile(resolve(sprites, `${name}.${ext}`), Buffer.from(await resp.arrayBuffer()));
    }
  }
}

await writeFile(resolve(out, "VERSION"), `@protomaps/basemaps ${version} lang=${LANG}\n`);
console.log(`Wrote ${FLAVORS.length} flavors (basemaps ${version}) to ${out}`);
