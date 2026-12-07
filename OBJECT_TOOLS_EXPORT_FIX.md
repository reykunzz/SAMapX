# Object Tools Export Fix

Patch for the OBJ/MTL -> DFF/TXD/COL pipeline in SAMapX v1.9.22.

## Changes

- MTL `map_Kd` parsing now strips quotes and path prefixes.
- If a Blender-exported MTL has no `map_Kd`, Object Tools attempts a conservative name match between material names and selected texture filenames. This covers `concrete.002` -> `concrete_bc`, `redwood.002` -> `t_tiled_redwood_bc`, and `roof.002` -> `roof_bc`.
- Missing OBJ vertex normals are recalculated from adjacent faces instead of assigning the same default normal to every missing corner.
- Mesh splitting preserves the texture and missing-normal metadata, counts unique vertices per triangle correctly, and keeps each DFF geometry within the 16-bit vertex-index limit.
- DFF writing validates vertex/UV/normal counts and triangle indices before serializing geometry.
- Export log reports each material-to-texture assignment.

## Validation performed

- `ObjTools.kt` compiled independently with `kotlinc`.
- A focused material mapping test passed.
- The supplied `LOD0_concrete_house_004.obj` + `.mtl` were parsed and passed through `ObjBuilder` using placeholder 4x4 texture pixel buffers. The build produced a DFF, TXD and COL; the three materials mapped as expected; the mesh split into six DFF geometry parts; and the index validation passed.

## Important limitation

This is a source patch, not a verified Android APK. The full Android Gradle build and an in-game test on GTA SA Android 2.00/2.10 were not available in this environment. The patch fixes confirmed material mapping and mesh-data validation issues, but the black/oversized appearance in the screenshot must still be checked using a freshly exported DFF and its matching TXD in the game.
