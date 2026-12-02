# FabricLink icon

- `glyph.svg`: the mark, one stroked path in a 100-unit box (stroke 12, butt caps):
  `M18 38H53M71 38H82M18 62H29M47 62H82M38 18V29M38 47V82M62 18V53M62 71V82`.
- `icon.svg`: the full-colour icon, the white glyph on a #1F4E79 rounded square (radius 22.5%),
  the glyph's 100-unit box at 200/240 of the tile.
- Monochrome uses (Android themed icon and notification, macOS menu bar template) use the glyph alone.
- `node branding/render.mjs` regenerates every derived file from the two SVGs (needs `npm install` in
  `desktop/app`; it rasterises with Playwright's Chromium and runs `tauri icon`): the desktop icons in
  `desktop/app/src-tauri/icons` (transparent margin, tile 868/1024, plus `tray-template.png`),
  `desktop/app/src/assets/logo.png`, and the Android drawables and `values/brand.xml`.
