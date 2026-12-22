# Headless Blender for Docker SBX

This optional mixin adds Blender with its embedded Python API (`bpy`), FFmpeg,
FFprobe, Pillow and NumPy. Use Pillow for still-image previews, FFprobe for
stream metadata and FFmpeg for sampling video frames.

## Enable on the host

Add this entry under `kits:` in the repository's root `sbxenv.yaml`. Match
`kit-yallmo`'s `image` tag or digest: the mixin resolves Ubuntu packages against
that image's native libraries and Python. It does not need `kit-docker`, a GPU,
a display server, new mounts or extra runtime privileges.

```yaml
  - source: ./docker/yallmo-sandbox/kit-blender
    args:
      image: docker.io/fmgp/yallmo:latest
```

## Verify and render

Inside SBX, from the checkout root, run:

```sh
python3 docker/yallmo-sandbox/kit-blender/smoke.py
```

The build runs the same check as `agent` on a fresh workload with networking
disabled. It renders a five-second Cycles CPU animation, saves an editable
`.blend`, makes a still thumbnail, encodes H.264, checks the MP4 duration and
samples five JPEG previews. Temporary outputs are removed automatically.

To keep the example files, use a new directory and run the Blender script directly:

```sh
kit="$PWD/docker/yallmo-sandbox/kit-blender"
mkdir blender-demo && cd blender-demo || exit 1
blender --background --factory-startup --python-exit-code 1 --python "$kit/render.py"
ffmpeg -framerate 2 -start_number 1 -i frame-%04d.png -c:v libx264 -pix_fmt yuv420p clip.mp4
ffprobe -v error -show_streams -of json clip.mp4
```

Run scripts that `import bpy` with `blender --background --python-exit-code 1
--python script.py`, not plain `python3`. The kit uses Blender's matching API
rather than installing a second Blender build from PyPI.
