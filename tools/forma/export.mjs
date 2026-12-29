import { mkdirSync, writeFileSync } from 'node:fs';
import { mergeVertices } from 'three/addons/utils/BufferGeometryUtils.js';
import { createModel, products } from './products.mjs';

const destinations = ['androidApp/src/main/assets/forma', 'iosApp/iosApp/FormaAssets'];
const stride = 32;

function encodePart(mesh, firstVertex, indices) {
  const { geometry, material } = mesh;
  geometry.deleteAttribute('uv');
  // Weld the longitude seam and collapsed rings before calculating smooth
  // normals. Keep the split edges and normals of the hard-surface parts.
  const part = mergeVertices(geometry, 1e-6);
  const triangles = part.index.array;
  const faces = [];
  for (let i = 0; i < triangles.length; i += 3) {
    const a = triangles[i], b = triangles[i + 1], c = triangles[i + 2];
    if (a === b || a === c || b === c) continue;
    faces.push(a, b, c);
    indices.push(firstVertex + a, firstVertex + b, firstVertex + c);
  }
  part.setIndex(faces);
  if (!part.attributes.normal) part.computeVertexNormals();
  part.applyMatrix4(mesh.matrixWorld);

  const { position, normal } = part.attributes;
  const emission = material.emissive.clone().multiplyScalar(material.emissiveIntensity);
  const finish = [
    ...material.color.clone().convertLinearToSRGB().toArray(), material.roughness,
    ...emission.toArray(), material.metalness,
  ].map(value => Math.round(value * 255));
  const data = Buffer.alloc(position.count * stride);
  for (let i = 0; i < position.count; i++) {
    const offset = i * stride;
    for (let j = 0; j < 3; j++) {
      data.writeFloatLE(position.getComponent(i, j), offset + j * 4);
      data.writeFloatLE(normal.getComponent(i, j), offset + 12 + j * 4);
    }
    data.set(finish, offset + 24);
  }
  return data;
}

for (const { id } of products) {
  const model = createModel(id);
  model.updateMatrixWorld(true);
  const vertices = [], indices = [];
  let count = 0;
  model.traverse(mesh => {
    if (!mesh.isMesh) return;
    const data = encodePart(mesh, count, indices);
    count += data.length / stride;
    vertices.push(data);
  });
  if (count > 65536) throw new RangeError(id + ' exceeds the 16-bit index range');

  const header = Buffer.alloc(16);
  header.write('FRM1');
  header.writeUInt32LE(count, 4);
  header.writeUInt32LE(indices.length, 8);
  header.writeUInt32LE(stride, 12);
  const elements = Buffer.alloc(indices.length * 2);
  indices.forEach((value, i) => elements.writeUInt16LE(value, i * 2));
  const file = Buffer.concat([header, ...vertices, elements]);
  for (const dir of destinations) {
    mkdirSync(dir, { recursive: true });
    writeFileSync(dir + '/forma_' + id + '.mesh', file);
  }
  console.log(id, count, 'vertices,', indices.length / 3, 'triangles,', file.length, 'bytes');
}
