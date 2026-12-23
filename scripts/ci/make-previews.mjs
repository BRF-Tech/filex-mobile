// Files whose previews are known to fetch a part of themselves from a public
// CDN when nobody gave them a copy, for the device tests: a 3D model whose
// mesh is packed with Draco (@google/model-viewer takes the decoder from
// www.gstatic.com as soon as a model names it) and a Lottie animation.

/** A glTF binary with one triangle, its mesh named as packed. The packed bytes are none: the decoder is asked for first. */
export function makeDracoModel() {
  const draco = 'KHR_draco_mesh_compression';
  const json = JSON.stringify({
    asset: { version: '2.0', generator: 'filex device tests' },
    extensionsUsed: [draco],
    extensionsRequired: [draco],
    scene: 0,
    scenes: [{ nodes: [0] }],
    nodes: [{ mesh: 0 }],
    meshes: [{ primitives: [{ attributes: { POSITION: 0 }, extensions: { [draco]: { bufferView: 0, attributes: { POSITION: 0 } } } }] }],
    accessors: [{ componentType: 5126, count: 3, type: 'VEC3', min: [0, 0, 0], max: [1, 1, 0] }],
    buffers: [{ byteLength: 16 }],
    bufferViews: [{ buffer: 0, byteLength: 16 }],
  });
  const chunk = (type, body) => {
    const head = Buffer.alloc(8);
    head.writeUInt32LE(body.length, 0);
    head.write(type, 4, 'latin1');
    return Buffer.concat([head, body]);
  };
  const body = Buffer.concat([
    chunk('JSON', Buffer.from(json.padEnd(Math.ceil(json.length / 4) * 4), 'latin1')),
    chunk('BIN\0', Buffer.alloc(16)),
  ]);
  const head = Buffer.alloc(12);
  head.write('glTF', 0, 'latin1');
  head.writeUInt32LE(2, 4);
  head.writeUInt32LE(12 + body.length, 8);
  return Buffer.concat([head, body]);
}

/** A Lottie animation of nothing, one second long; `name` is in its text. */
export function makeLottie(name) {
  return Buffer.from(JSON.stringify({ v: '5.7.4', fr: 30, ip: 0, op: 30, w: 100, h: 100, nm: name, ddd: 0, assets: [], layers: [] }, null, 2));
}
