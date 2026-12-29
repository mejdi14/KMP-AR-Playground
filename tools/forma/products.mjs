// Forma geometry from demos/product-ar/products.js at cd48797. The exporter
// handles seam welding and smooth normals after all profile edits.
import * as THREE from 'three';

export const products = [
  { id: 'halo', color: '#e63716' },
  { id: 'cove', color: '#2652ae' },
  { id: 'reed', color: '#91a68a' },
];

function surface(color, roughness, metalness = 0) {
  return new THREE.MeshStandardMaterial({ color, roughness, metalness });
}

function part(group, geometry, material, x = 0, y = 0, z = 0) {
  const mesh = new THREE.Mesh(geometry, material);
  mesh.position.set(x, y, z);
  group.add(mesh);
  return mesh;
}

// Profiles run up the outside and return down the inside.
function turned(profile, segments = 80) {
  return new THREE.LatheGeometry(profile.map(([r, y]) => new THREE.Vector2(r, y)), segments);
}

function halo(group, color) {
  const lacquer = surface(color, 0.26, 0.12);
  const brass = surface('#d5a35b', 0.32, 0.55);
  const trim = surface('#56281a', 0.5);
  const opal = new THREE.MeshStandardMaterial({ color: '#fff3d4', emissive: '#ffcb82', emissiveIntensity: 0.62 });

  part(group, turned([[0, 0], [0.181, 0], [0.181, 0.022], [0, 0.022]]), trim);
  part(group, turned([
    [0, 0.016], [0.188, 0.016], [0.201, 0.019], [0.206, 0.028],
    [0.206, 0.407], [0.203, 0.417], [0.195, 0.423], [0, 0.423],
  ]), lacquer);
  part(group, turned([[0.061, 0.423], [0.061, 0.433], [0.045, 0.437], [0.045, 0.56]]), brass);
  part(group, new THREE.SphereGeometry(0.148, 48, 24), opal, 0, 0.595).scale.y = 0.78;
  part(group, new THREE.CylinderGeometry(0.467, 0.464, 0.008, 80), opal, 0, 0.553);

  const dome = [[0.461, 0.554], [0.461, 0.541], [0.465, 0.535], [0.474, 0.535], [0.48, 0.542]];
  for (let i = 0; i <= 32; i++) {
    const t = i * Math.PI / 64;
    dome.push([0.48 * Math.cos(t), 0.555 + 0.445 * Math.sin(t)]);
  }
  const shade = turned(dome, 96);
  // All meridians share the same vertical normal at the crown.
  for (let i = dome.length - 1; i < shade.attributes.normal.count; i += dome.length) {
    shade.attributes.normal.setXYZ(i, 0, 1, 0);
  }
  part(group, shade, lacquer);
  // Brass dimmer with a dark bezel and an engraved index line on its face.
  part(group, new THREE.CylinderGeometry(0.046, 0.046, 0.014, 40), trim, 0, 0.28, 0.204).rotation.x = Math.PI / 2;
  part(group, new THREE.CylinderGeometry(0.036, 0.039, 0.038, 40), brass, 0, 0.28, 0.225).rotation.x = Math.PI / 2;
  part(group, new THREE.BoxGeometry(0.004, 0.021, 0.002), trim, 0, 0.3, 0.244);
}

function signedPower(x, power) {
  return Math.sign(x) * Math.pow(Math.abs(x), power);
}

function cove(group, color) {
  const wool = surface(color, 0.94);
  const seam = surface('#193b87', 0.97);
  const oak = surface('#593526', 0.53);
  const piped = points => new THREE.TubeGeometry(new THREE.CatmullRomCurve3(points, true), 96, 0.005, 6, true);

  for (const x of [-1, 1]) {
    for (const z of [-1, 1]) {
      const foot = part(group, new THREE.CylinderGeometry(0.049, 0.028, 0.25, 16), oak, 0.327 * x, 0.126, 0.292 * z);
      foot.rotation.set(0.15 * z, 0, -0.15 * x);
    }
  }

  // Squared-off, softly crowned cushions. Weld the sphere's seam by using
  // an indexed ring for each latitude and wrapping the longitude index.
  function cushion(width, height, depth, y, z, material) {
    const vertices = [];
    const indices = [];
    const edge = [];
    for (let j = 0; j <= 24; j++) {
      const phi = (j / 24 - 0.5) * Math.PI;
      const radius = Math.pow(Math.cos(phi), 0.56);
      for (let i = 0; i < 64; i++) {
        const angle = i * Math.PI / 32;
        const px = width * radius * signedPower(Math.cos(angle), 0.48);
        const py = height * signedPower(Math.sin(phi), 0.56);
        const pz = depth * radius * signedPower(Math.sin(angle), 0.48);
        vertices.push(px, py, pz);
        if (j === 12) edge.push(new THREE.Vector3(px, 0, pz));
        if (j === 24) continue;
        const a = j * 64 + i;
        const b = j * 64 + (i + 1) % 64;
        indices.push(a, a + 64, b, b, a + 64, b + 64);
      }
    }
    const geometry = new THREE.BufferGeometry();
    geometry.setAttribute('position', new THREE.Float32BufferAttribute(vertices, 3));
    geometry.setIndex(indices);
    part(group, geometry, material, 0, y, z);
    part(group, piped(edge), seam, 0, y, z);
  }
  cushion(0.478, 0.095, 0.442, 0.273, -0.012, seam);
  cushion(0.375, 0.109, 0.361, 0.398, 0.076, wool);

  // The arms flow into a single high back. Each ring wraps around the
  // chair, with a round cap at either end of the opening.
  const path = new THREE.CatmullRomCurve3([
    [-0.411, 0.624, 0.312], [-0.411, 0.655, 0.065], [-0.371, 0.832, -0.215],
    [-0.24, 0.96, -0.341], [0, 1, -0.371], [0.24, 0.96, -0.341],
    [0.371, 0.832, -0.215], [0.411, 0.655, 0.065], [0.411, 0.624, 0.312],
  ].map(p => new THREE.Vector3(...p)));
  const rim = [];
  for (const side of [1, -1]) {
    for (let i = 0; i <= 64; i++) {
      const t = side === 1 ? i / 64 : 1 - i / 64;
      const point = path.getPoint(t);
      const tangent = path.getTangent(t);
      const normal = new THREE.Vector3(tangent.z, 0, -tangent.x).normalize();
      rim.push({ center: point, offset: normal.multiplyScalar(side * 0.091) });
    }
    const tip = path.getPoint(side === 1 ? 1 : 0);
    for (let i = 1; i < 12; i++) {
      const angle = Math.PI * i / 12;
      // Both tips traverse from +X to -X as the return path runs backwards.
      const offset = new THREE.Vector3(0.091 * Math.cos(angle), 0, 0.091 * Math.sin(angle));
      rim.push({ center: tip, offset });
    }
  }
  const rings = [];
  const faces = [];
  for (let j = 0; j <= 24; j++) {
    const theta = j / 24 * Math.PI;
    const spread = j === 24 ? 0 : Math.pow(Math.sin(theta), 0.45);
    const height = (1 - signedPower(Math.cos(theta), 0.45)) / 2;
    rim.forEach(({ center, offset }, i) => {
      const y = 0.244 + (center.y - 0.244) * height;
      rings.push(center.x + offset.x * spread, y, center.z + offset.z * spread);
      if (j === 24) return;
      const n = rim.length;
      const a = j * n + i;
      const b = j * n + (i + 1) % n;
      faces.push(a, a + n, b, b, a + n, b + n);
    });
  }
  const wrap = new THREE.BufferGeometry();
  wrap.setAttribute('position', new THREE.Float32BufferAttribute(rings, 3));
  wrap.setIndex(faces);
  part(group, wrap, wool);
}

function reed(group, color) {
  const glaze = surface(color, 0.35);
  const profile = [
    [0, 0], [0.205, 0], [0.215, 0.008], [0.215, 0.033],
    [0.236, 0.045], [0.257, 0.072], [0.274, 0.126], [0.287, 0.228],
    [0.298, 0.365], [0.3, 0.49], [0.294, 0.586], [0.275, 0.659],
    [0.249, 0.716], [0.203, 0.774], [0.16, 0.816], [0.14, 0.855],
    [0.137, 0.914], [0.146, 0.964], [0.15, 0.988], [0.146, 0.997],
    [0.132, 1], [0.121, 0.994], [0.119, 0.983], [0.11, 0.923],
    [0.111, 0.852], [0.138, 0.79], [0.22, 0.697], [0.265, 0.573],
    [0.271, 0.39], [0.244, 0.15], [0.208, 0.071], [0, 0.071],
  ];
  const geometry = turned(profile, 240);
  geometry.deleteAttribute('normal'); // The flutes change the surface normals.
  const vertices = geometry.attributes.position;
  for (let i = 0; i < vertices.count; i++) {
    const row = i % profile.length;
    if (row < 4 || row > 18) continue;
    const [radius, y] = profile[row];
    const angle = Math.floor(i / profile.length) * Math.PI / 120;
    const flute = 0.012 * Math.min(1, (y - 0.033) * 18, (1 - y) * 10) * Math.cos(30 * angle);
    vertices.setXYZ(i, (radius + flute) * Math.sin(angle), y, (radius + flute) * Math.cos(angle));
  }
  part(group, geometry, glaze);
}

const builders = { halo, cove, reed };

export function createModel(id) {
  const product = products.find(item => item.id === id);
  if (!product) throw new RangeError(`Unknown product ${id}`);
  const model = new THREE.Group();
  const body = new THREE.Group();
  builders[id](body, product.color);
  const bounds = new THREE.Box3().setFromObject(body, true);
  const size = bounds.getSize(new THREE.Vector3());
  const scale = 1 / Math.max(size.x, size.y, size.z);
  body.scale.setScalar(scale);
  body.position.copy(bounds.getCenter(new THREE.Vector3())).multiplyScalar(-scale);
  body.position.y = -bounds.min.y * scale;
  model.add(body);
  return model;
}
