# Feature Graphic — AI Prompt

**Google Play spec:** PNG or JPEG, up to 15 MB, exactly **1024 × 500 px**.

## Key notes before you generate
- **This must be an EXTREMELY WIDE letterbox banner — 1024×500, a 2.05:1 ratio.**
  This is roughly twice as wide as it is tall. Most tools default to square or 3:2
  and will make it too tall. **Stress "ultra-wide cinematic banner, letterbox,
  landscape, NOT square, NOT 3:2"** and force the aspect ratio (see tool tips).
  If it comes back tall/square, regenerate — don't just crop, or you'll lose art.
- **Compose for a short, wide frame.** Elements should flow **left-to-right across
  the full width**, filling the frame edge to edge. Avoid a big empty dark band at
  the top — this is what makes it look like random art instead of a banner.
- **Make it read as marketing key art**, not a wallpaper: polished, promotional,
  app-store hero banner with a clear focal product (the buttons) and depth.
- **AI is unreliable at text.** Generate the art **without text** and add the
  "Precision Buttons" title yourself — so ask for **clear negative space on the
  left third** for a title/logo.
- **Play may crop or overlay the graphic** in some placements. Keep key elements
  in the center band and away from the extreme edges.

## Brand palette
- Cyan `#00E5FF`
- Magenta `#FF2266`
- Amber `#FFB300`
- Background: near-black `#0A0A0F`
- On-cyan dark text: `#001F26`

---

## Primary prompt
```
Ultra-wide cinematic app-store feature banner, letterbox 2.05:1 aspect ratio
(1024x500), professional mobile-game marketing key art — landscape, NOT square.
A dark near-black background (#0A0A0F) with a neon perspective grid floor that
recedes toward the horizon and fills the entire width edge to edge. Soft radial
glows in cyan (#00E5FF), magenta (#FF2266), and amber (#FFB300) wash across the
scene. Three large glossy circular game buttons — cyan, magenta, and amber —
sit in a horizontal row across the center-right, floating just above the grid,
each casting a bright colored glow and reflection on the floor, like premium
on-screen game controls. Slim neon crosshair/target reticles hover above the
buttons, color-matched, connected by thin glowing motion lines. Balanced
horizontal composition that fills the short wide frame top to bottom with depth
and atmosphere — no empty dead space at the top. Leave the left third as clean
dark negative space for a title. High-contrast, premium, polished, promotional,
vector-crisp, high detail, subtle vignette. No text, no words, no letters.
```

## Negative prompt (if supported)
```
text, words, letters, watermark, logo, ui clutter, low contrast, blurry, noisy,
jpeg artifacts, people, hands, realistic photo, cartoon mascot
```

## Optional variation (simpler / bolder hero)
```
Ultra-wide cinematic app-store feature banner, letterbox 2.05:1 aspect ratio
(1024x500), landscape, NOT square. Dark near-black background (#0A0A0F) with a
neon perspective grid floor filling the full width and soft cyan/magenta glows.
A single oversized glossy magenta (#FF2266) circular "action" button, center-
right, glowing brightly with a floor reflection, and a cyan (#00E5FF) crosshair
target above it linked by a thin glowing motion line. Bold minimalist hero
composition that fills the short wide frame with depth; lots of clean dark
negative space on the left third for a title. Premium promotional key art,
sharp, crisp, high detail. No text, no words, no letters.
```

---

## After generating
1. Drop the art into any editor.
2. Add **"Precision Buttons"** in the left negative space — bold, white, with a
   cyan accent (matches the app title style).
3. Export at exactly **1024 × 500 PNG**.

## Tool-specific tips
- **Midjourney:** append `--ar 2:1` (or `--ar 41:20` for exact 1024:500). It won't
  hit exact px; downscale/crop to 1024×500 after.
- **DALL·E 3 / ChatGPT / GPT image:** these only output square or 3:2 (like the
  1536×1024 that came out too tall). Explicitly say **"ultra-wide 2.05:1 letterbox
  banner, landscape"**, generate the widest option, then crop the top/bottom to
  1024×500. Expect to crop.
- **Imagen / Gemini:** state "1024x500 wide banner, 2.05:1 letterbox aspect ratio,
  landscape not square" explicitly.
- Any tool: if it returns a square or 3:2 (too tall), **regenerate** and stress
  "ultra-wide horizontal / landscape letterbox banner, NOT square, NOT 3:2." Do
  not rely on cropping alone — cropping a tall image loses most of the art.
