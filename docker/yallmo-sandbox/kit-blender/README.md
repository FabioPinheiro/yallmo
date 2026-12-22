# Headless Blender for Docker SBX

This optional mixin supplies Blender with its embedded Python API (`bpy`),
FFmpeg, FFprobe, Pillow, NumPy and pyembroidery. It ships no workshop profiles,
export scripts, examples or tests. The [digital-fabrication skill](../../../yallmo-storage/skills/digital-fabrication/SKILL.md)
owns those workflows. Changes to the skill require no image rebuild unless the
dependencies change.

## Enable on the host

Check for this entry under `kits:` in the repository's root `sbxenv.yaml`.
Match `kit-yallmo`'s `image` tag or digest: the mixin resolves Ubuntu packages
against that image's native libraries and Python. It does not need `kit-docker`,
a GPU, a display server, new mounts or extra runtime privileges.

```yaml
  - source: ./docker/yallmo-sandbox/kit-blender
    args:
      image: docker.io/fmgp/yallmo:latest
```

The build downloads Ubuntu packages and the checksum-pinned pyembroidery
1.5.1 wheel. The check stage runs offline as `agent` against a fresh workload
without the skills mount. It verifies Cycles CPU rendering, editable scene
output, still and video previews, H.264 encoding and JEF/DST exchange between
Blender and system Python. The scripts run only in the check stage; the final
mixin contains the dependencies and a `build-checked` marker.

## Verify inside SBX

From the checkout root, check the installed dependencies and, separately,
the skill's exporters:

```sh
python3 docker/yallmo-sandbox/kit-blender/tests/smoke.py
python3 yallmo-storage/skills/digital-fabrication/tests/check_exports.py
```

Both checks clean up their temporary outputs. For scripts importing `bpy`,
run `blender --background --factory-startup --python-exit-code 1 --python script.py`,
not plain `python3`.
