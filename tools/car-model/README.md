# Peugeot 206 CC launcher asset

Run from the repository root in PowerShell. Use the complete animated
`build206` export, with its original names, metre scale, transforms, UVs,
embedded images and morphs. The launcher asset is ignored by Git.

```powershell
fnm use 26.13.0
npm.cmd ci --prefix tools/car-model
$source = "$HOME\.t3\scratch\2026-12-07-can-you-extract-the-peugeot-d239ed2b\peugeot_206cc_export\peugeot_206cc.glb"
$asset = "launcher/app/src/main/assets/model/peugeot_206cc_lite.glb"
node tools/car-model/optimize_car_model.mjs --input $source --output $asset
Get-FileHash $asset
```

The script replaces the output after validating it. Use a separate output
path to preview edits. The input and output must be distinct. The build runs
offline once dependencies are installed. For byte comparisons use Windows
x64, Node 26.13.0, npm 11.20.0 and the lockfile here. Native image encoding
can differ across platforms.

| File | SHA-256 |
| --- | --- |
| Full export | `0633f5a4b2ae01ec39f584432c1aa33edc4313a3e09055b73dfe6e5bfa787064` |
| Generated asset | `7c9013b3ad444aa11156d384208b7533951a66cbecb0c9d20a6119df2c79eddc` |

With the master above the output is 1,090,116 bytes, with 37,160 stored
triangles, 41,142 triangles across all instances, 52 instanced primitives
and 22 materials. Paint, glazing, plates, covers and independent light
surfaces account for 31 primitives. The remaining 21 are 20 palette draws
and one draw for the dashboard's repeating texture.

## Textured shader

Ship this GLB with the matching `car_lit_tex.filamat`. The two nearest-filtered
27×1 PNGs store sRGB colour and linear roughness (green) and metallic (blue).
The shader multiplies these samples by the glTF factors. Every triangle
in the palette uses a constant UV at a texel centre. The dashboard and
plate share a white 1×1 metallic-roughness map to keep their scalar finishes.
Rebuild just this shader with Filament 1.70.0 when changing its source.

```powershell
matc -a opengl -p mobile -O -o launcher/app/src/main/assets/mat/car_lit_tex.filamat launcher/materials/car_lit_tex.mat
```

## What the build preserves

- The hierarchy and clip samplers for doors, bonnet, boot, windows, quarters,
  roof and wipers. It retains the steering, spinning wheel and antenna pivots.
  The front panes stop inside the door slots to prevent exposed glass.
- The antenna keeps all 460 triangles and a 1.15 mm offset along its
  exported normals. The antenna and window seals use satin `#22252A`.
- The antenna foot, windscreen surround, A-pillar trim, door and quarter
  seals, and folding roof strips bypass welding and simplification.
  `splitTrim` uses connected components in local coordinates for mixed
  primitives. The animated quarter seals keep all eight morph targets.
- The plate UVs and base texture select the textured shader before
  `PlateRenderer` supplies the live registration. Dashboard controls keep
  their own texture. Opaque lamp reflectors stay separate from blended lenses.
- Each wheel combines its rotating disc, rim, centre cap and tyre. The
  build checks indexed positions and normals, accounting for the mirrored
  rear discs, before sharing wheels on a side. Front calipers follow their
  steering pivots. Both fixed rear calipers share one draw. The hidden
  15-inch wheel option and baked ground shadow are removed. The launcher
  draws its own shadow.
- The tool repairs winding on the engine bay inserts and adds dark inner wheel and arch
  surfaces. Review the bounds in the script if moving panels, changing wheel
  size or replacing the master with another export.

The build rejects collapsed or inverted triangles on protected trim and
glass in the rest pose. It compares the decoded output's nodes, clips, samplers and morph
counts with the source, checks the lamp and plate bindings, and runs Khronos
glTF Validator before writing. It emits extension-free glTF 2.0 for the
launcher's Filament 1.70.0 material provider. Meshoptimizer runs at build time.
The printed `stored` counts include each mesh once. `perNode` includes each
instance, including any scale-zero source nodes. Actual GPU draws depend on
culling and render passes.
