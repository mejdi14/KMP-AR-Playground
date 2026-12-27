import { Matrix4, Quaternion, Vector3 } from 'three';

// Solve a small overdetermined system by pivoted elimination of Aᵀ[A|b].
// Each input row is one equation with its right-hand side appended.
function leastSquares(rows) {
  const n = rows[0].length - 1;
  const matrix = Array.from({ length: n }, () => new Float64Array(n + 1));
  for (const row of rows) {
    for (let i = 0; i < n; i++) {
      for (let j = 0; j <= n; j++) matrix[i][j] += row[i] * row[j];
    }
  }
  for (let i = 0; i < n; i++) {
    let pivot = i;
    for (let k = i + 1; k < n; k++) {
      if (Math.abs(matrix[k][i]) > Math.abs(matrix[pivot][i])) pivot = k;
    }
    [matrix[i], matrix[pivot]] = [matrix[pivot], matrix[i]];
    const divisor = matrix[i][i];
    if (Math.abs(divisor) < 1e-10) return null;
    for (let j = i; j <= n; j++) matrix[i][j] /= divisor;
    for (let k = 0; k < n; k++) {
      if (k === i) continue;
      const factor = matrix[k][i];
      for (let j = i; j <= n; j++) matrix[k][j] -= factor * matrix[i][j];
    }
  }
  return matrix.map(row => row[n]);
}

// Fit a plane-to-image homography in normalized camera coordinates. Its first
// two columns give the board axes, and their lengths determine camera distance.
function initialPose(points) {
  const equations = [];
  for (const { right: x, front: z, u, v } of points) {
    equations.push([x, z, 1, 0, 0, 0, -u * x, -u * z, u],
                   [0, 0, 0, x, z, 1, -v * x, -v * z, v]);
  }
  const h = leastSquares(equations);
  if (!h) return null;
  const right = new Vector3(h[0], h[3], -h[6]);
  const front = new Vector3(h[1], h[4], -h[7]);
  const distance = 2 / (right.length() + front.length());
  const position = new Vector3(h[2], h[5], -1).multiplyScalar(distance);
  const up = new Vector3().crossVectors(front, right).normalize();
  right.normalize();
  front.crossVectors(right, up);
  const rotation = new Quaternion().setFromRotationMatrix(new Matrix4().makeBasis(right, up, front));
  return { position, rotation };
}

// Refine a rigid transform against actual pixel positions. When one tag is
// briefly covered, freeze tilt and solve only translation to avoid pose flips.
export function estimatePose(corners, width, height, focal, previousRotation) {
  const points = corners.map(point => ({
    ...point, u: (point.x - width / 2) / focal, v: (height / 2 - point.y) / focal,
  }));
  const partial = points.length === 4;
  const pose = initialPose(points);
  if (!pose || (partial && !previousRotation)) return null;
  const { position, rotation } = pose;
  if (partial) rotation.copy(previousRotation);

  for (let step = 0; step <= 5; step++) {
    const rows = [];
    let error = 0;
    for (const point of points) {
      const { x, y, z } = new Vector3(point.right, 0, point.front).applyQuaternion(rotation);
      const depth = -position.z - z;
      if (depth < 0.1) return null;
      const u = (position.x + x) / depth;
      const v = (position.y + y) / depth;
      error += (u - point.u) ** 2 + (v - point.v) ** 2;
      // Linearize projection w.r.t. camera translation and a small rotation
      // about the board center. Weight by inverse depth for image-space error.
      const du = [1, 0, u];
      const dv = [0, 1, v];
      if (!partial) {
        du.push(u * y, z - u * x, -y);
        dv.push(v * y - z, -v * x, x);
      }
      rows.push([...du.map(a => a / depth), point.u - u],
                [...dv.map(a => a / depth), point.v - v]);
    }
    if (step === 5 || error < 1e-10) {
      const normal = new Vector3(0, 1, 0).applyQuaternion(rotation);
      const rms = focal * Math.sqrt(error / points.length);
      if (normal.dot(position) >= 0 || !Number.isFinite(rms) || rms > Math.max(4, focal * 0.009)) return null;
      return pose;
    }
    const delta = leastSquares(rows);
    if (!delta) return null;
    position.add(new Vector3(...delta.slice(0, 3)));
    if (!partial) {
      const axis = new Vector3(...delta.slice(3));
      const angle = axis.length();
      if (angle > 0) rotation.premultiply(new Quaternion().setFromAxisAngle(axis.normalize(), angle));
    }
  }
}
