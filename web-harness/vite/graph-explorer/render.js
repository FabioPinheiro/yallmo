import { INITIAL_LABEL_CAPACITY, INITIAL_SHAPE_CAPACITY, STRIDE } from './engine.js';
import { ATLAS } from './labels.js';

const shaderSource = /* wgsl */ `
struct Viewport { size: vec2f };
@group(0) @binding(0) var<uniform> viewport: Viewport;
@group(0) @binding(1) var atlas: texture_2d<f32>;
@group(0) @binding(2) var textSampler: sampler;

struct Vertex {
  @builtin(position) position: vec4f,
  @location(0) corner: vec2f,
  @location(1) @interpolate(flat) size: vec2f,
  @location(2) @interpolate(flat) color: vec4f,
  @location(3) @interpolate(flat) style: f32,
};

@vertex fn vertex(
  @builtin(vertex_index) index: u32,
  @location(0) rect: vec4f,
  @location(1) color: vec4f,
  @location(2) style: f32,
) -> Vertex {
  let corners = array<vec2f, 4>(vec2f(0,0), vec2f(1,0), vec2f(0,1), vec2f(1,1));
  let corner = corners[index];
  let ndc = ((rect.xy + corner * rect.zw) / viewport.size) * 2.0 - 1.0;
  return Vertex(vec4f(ndc.x, -ndc.y, 0, 1), corner, rect.zw, color, style);
}

@fragment fn shape(v: Vertex) -> @location(0) vec4f {
  let radius = min(v.style, min(v.size.x, v.size.y) * 0.5);
  let p = abs((v.corner - 0.5) * v.size) - (v.size * 0.5 - radius);
  let distance = length(max(p, vec2f(0))) + min(max(p.x, p.y), 0.0) - radius;
  let feather = max(fwidth(distance), 0.01);
  let alpha = v.color.a * (1.0 - smoothstep(-feather, 0.0, distance));
  return vec4f(v.color.rgb * alpha, alpha);
}

@fragment fn text(v: Vertex) -> @location(0) vec4f {
  let tile = vec2f(v.style % ${ATLAS.columns}.0, floor(v.style / ${ATLAS.columns}.0));
  let tilePixels = vec2f(${ATLAS.width}, ${ATLAS.height});
  let uv = (tile + (v.corner * (tilePixels - 1.0) + 0.5) / tilePixels) / vec2f(${ATLAS.columns}, ${ATLAS.rows});
  let alpha = textureSample(atlas, textSampler, uv).a * v.color.a;
  return vec4f(v.color.rgb * alpha, alpha);
}
`;

const blendComponent = { srcFactor: 'one', dstFactor: 'one-minus-src-alpha' };

export async function prepareWebGPU(atlas) {
  const gpu = globalThis.navigator?.gpu;
  if (!gpu) throw new Error('WebGPU not exposed in the worker');
  const adapter = await gpu.requestAdapter();
  if (!adapter) throw new Error('WebGPU adapter unavailable');
  const device = await adapter.requestDevice();
  try {
    const format = gpu.getPreferredCanvasFormat();
    const shader = device.createShaderModule({ label: 'Graph Explorer quads and atlas', code: shaderSource });
    const layout = {
      arrayStride: STRIDE * 4,
      stepMode: 'instance',
      attributes: [
        { shaderLocation: 0, offset: 0, format: 'float32x4' },
        { shaderLocation: 1, offset: 16, format: 'float32x4' },
        { shaderLocation: 2, offset: 32, format: 'float32' },
      ],
    };
    const pipeline = (entryPoint) => device.createRenderPipelineAsync({
      layout: 'auto', vertex: { module: shader, entryPoint: 'vertex', buffers: [layout] },
      fragment: { module: shader, entryPoint, targets: [{ format, blend: { color: blendComponent, alpha: blendComponent } }] },
    });
    const [shapePipeline, textPipeline] = await Promise.all([pipeline('shape'), pipeline('text')]);
    const texture = device.createTexture({
      size: [atlas.canvas.width, atlas.canvas.height], format: 'rgba8unorm',
      usage: GPUTextureUsage.TEXTURE_BINDING | GPUTextureUsage.COPY_DST | GPUTextureUsage.RENDER_ATTACHMENT,
    });
    const uploadedRevisions = atlas.tiles.map(() => 0);
    function uploadLabels() {
      let left = atlas.canvas.width, top = atlas.canvas.height, right = 0, bottom = 0;
      for (let slot = 0; slot < atlas.tiles.length; slot++) {
        const { x, y, revision } = atlas.tiles[slot];
        if (uploadedRevisions[slot] === revision) continue;
        uploadedRevisions[slot] = revision;
        left = Math.min(left, x);
        top = Math.min(top, y);
        right = Math.max(right, x + ATLAS.width);
        bottom = Math.max(bottom, y + ATLAS.height);
      }
      if (right) {
        const origin = [left, top];
        device.queue.copyExternalImageToTexture({ source: atlas.canvas, origin }, { texture, origin },
          [right - left, bottom - top]);
      }
    }
    const sampler = device.createSampler({ minFilter: 'linear', magFilter: 'linear' });
    const buffer = (size, usage) => device.createBuffer({ size, usage: usage | GPUBufferUsage.COPY_DST });
    const uniform = buffer(8, GPUBufferUsage.UNIFORM);
    const indices = buffer(12, GPUBufferUsage.INDEX);
    device.queue.writeBuffer(indices, 0, new Uint16Array([0, 1, 2, 2, 1, 3]));
    const plane = (capacity) => ({ target: buffer(capacity * STRIDE * 4, GPUBufferUsage.VERTEX) });
    const shapes = plane(INITIAL_SHAPE_CAPACITY);
    const labels = plane(INITIAL_LABEL_CAPACITY);
    const bind = (p, entries) => device.createBindGroup({
      layout: p.getBindGroupLayout(0), entries: [{ binding: 0, resource: { buffer: uniform } }, ...entries],
    });
    const shapeGroup = bind(shapePipeline, []);
    const textGroup = bind(textPipeline, [{ binding: 1, resource: texture.createView() }, { binding: 2, resource: sampler }]);
    const attach = (canvas) => {
      const context = canvas.getContext('webgpu');
      if (!context) throw new Error('WebGPU canvas context unavailable');
      context.configure({ device, format, alphaMode: 'premultiplied' });
      return {
        resize(width, height) { device.queue.writeBuffer(uniform, 0, new Float32Array([width, height])); },
        draw(batch) {
          const view = context.getCurrentTexture().createView();
          let first = true;
          function submit(text) {
            const encoder = device.createCommandEncoder();
            const pass = encoder.beginRenderPass({ colorAttachments: [{
              view, loadOp: first ? 'clear' : 'load', storeOp: 'store', clearValue: [0, 0, 0, 0],
            }] });
            pass.setIndexBuffer(indices, 'uint16');
            const draw = (pipeline, group, plane, data) => {
              if (!data?.length) return;
              if (data.byteLength > plane.target.size) {
                const larger = buffer(Math.max(data.byteLength, plane.target.size * 2), GPUBufferUsage.VERTEX);
                plane.target.destroy();
                plane.target = larger;
              }
              device.queue.writeBuffer(plane.target, 0, data);
              pass.setPipeline(pipeline);
              pass.setBindGroup(0, group);
              pass.setVertexBuffer(0, plane.target);
              pass.drawIndexed(6, data.length / STRIDE);
            };
            if (first) draw(shapePipeline, shapeGroup, shapes, batch.shapes);
            draw(textPipeline, textGroup, labels, text);
            pass.end();
            device.queue.submit([encoder.finish()]);
            first = false;
          }
          // Submit each pass before the next atlas upload or instance-buffer write.
          atlas.forEachBatch(batch.labels, (text) => {
            uploadLabels();
            submit(text);
          });
          if (first) submit();
        },
      };
    };
    return { device, attach };
  } catch (error) {
    device.destroy();
    throw error;
  }
}

export function createCanvas2D(canvas, atlas) {
  const context = canvas.getContext('2d');
  if (!context) throw new Error('Worker Canvas 2D is unavailable');
  const tinted = new OffscreenCanvas(atlas.canvas.width, atlas.canvas.height);
  const tint = tinted.getContext('2d');
  if (!tint) throw new Error('Worker tinted text atlas is unavailable');
  const tintedTiles = atlas.tiles.map(() => ({ revision: 0, color: '' }));
  const colorAt = (batch, i) => `rgb(${batch[i + 4] * 255} ${batch[i + 5] * 255} ${batch[i + 6] * 255})`;
  return {
    resize(width, height) { context.setTransform(canvas.width / width, 0, 0, canvas.height / height, 0, 0); },
    draw({ shapes, labels }) {
      context.save();
      context.resetTransform();
      context.clearRect(0, 0, canvas.width, canvas.height);
      context.restore();
      for (let i = 0; i < shapes.length; i += STRIDE) {
        context.fillStyle = colorAt(shapes, i);
        context.globalAlpha = shapes[i + 7];
        context.beginPath();
        context.roundRect(shapes[i], shapes[i + 1], shapes[i + 2], shapes[i + 3], shapes[i + 8]);
        context.fill();
      }
      atlas.forEachBatch(labels, (text) => {
        const { width, height } = ATLAS;
        for (let i = 0; i < text.length; i += STRIDE) {
          const slot = text[i + STRIDE - 1];
          const { x, y, revision } = atlas.tiles[slot];
          const cached = tintedTiles[slot];
          const color = colorAt(text, i);
          if (cached.revision !== revision || cached.color !== color) {
            tint.clearRect(x, y, width, height);
            tint.drawImage(atlas.canvas, x, y, width, height, x, y, width, height);
            // Recolor the glyphs without changing alpha or touching neighboring tiles.
            tint.globalCompositeOperation = 'source-atop';
            tint.fillStyle = color;
            tint.fillRect(x, y, width, height);
            tint.globalCompositeOperation = 'source-over';
            cached.revision = revision;
            cached.color = color;
          }
          context.globalAlpha = text[i + 7];
          context.drawImage(tinted, x, y, width, height, text[i], text[i + 1], text[i + 2], text[i + 3]);
        }
      });
      context.globalAlpha = 1;
    },
  };
}
