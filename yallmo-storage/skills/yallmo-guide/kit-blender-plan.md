# Blender kit and visual feedback

**Partial implementation.** The optional Docker SBX kit provides the rendering and preview dependencies. Yallmo's visual feedback tools and the end-to-end agent review are still proposed.

## Goal

A Yallmo agent can turn a prompt into a short animated video, review its own renders and correct visible problems without asking the user to inspect previews.

## Scope

- **Yallmo:** Support `viewImage` for checking composition and lighting, and `viewVideo` for checking motion and timing. Both must return visual content the model can inspect, not just paths or metadata. For models without native video input, `viewVideo` could return ordered, timestamped frames.
- **Docker SBX:** [kit-blender](../../../docker/yallmo-sandbox/kit-blender/README.md) is an opt-in mixin. Run `bpy` scripts inside headless Blender. System Python has Pillow and NumPy for stills; FFprobe and FFmpeg inspect MP4s and extract preview frames. The offline build check renders a five-second animation and tests both preview paths without involving a model.
- **Hardware:** Use Cycles CPU rendering as the baseline. No GPU passthrough, display server or privileged container is required. GPU acceleration is optional on supported hosts.

## Fabrication skill and Docker boundary

The [digital-fabrication skill](../digital-fabrication/SKILL.md) owns the workshop profiles, modeling guidance, exporters and example-based tests. SBX can access it through the checkout or skills mount. The Docker kit supplies the runtime dependencies, including pyembroidery, and checks them without a skills mount. Neither exporters nor test scripts ship in the image. Only dependency changes require a rebuild. See the [verification commands](../../../docker/yallmo-sandbox/kit-blender/README.md#verify-inside-sbx) for both layers.

## Success check

In a CPU-only SBX with the kit enabled, the agent creates a five-second animation, inspects a still and a video preview, corrects a visible issue such as the subject moving out of frame, and verifies the revised MP4. The editable `.blend` file is also available.
