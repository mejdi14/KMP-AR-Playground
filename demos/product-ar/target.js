// The board is one unit wide. The same geometry drives the DOM and pose solver.
const pairs = { halo: [181, 846], cove: [302, 713], reed: [455, 568] };
const cell = 0.028;
const inset = 0.012;
const outer = 9 * cell; // Seven marker cells plus a white cell on every side.
const edge = 0.5 - inset - cell;
const side = 7 * cell;

function makeTag(code, second) {
  const tag = document.createElement('canvas');
  tag.width = tag.height = 9 * 24;
  tag.setAttribute('aria-hidden', 'true');
  Object.assign(tag.style, {
    position: 'absolute',
    width: outer * 100 + '%',
    height: outer * 100 + '%',
    [second ? 'bottom' : 'top']: inset * 100 + '%',
    [second ? 'right' : 'left']: inset * 100 + '%',
    imageRendering: 'pixelated',
  });
  const ctx = tag.getContext('2d');
  ctx.scale(24, 24);
  ctx.fillStyle = '#fff';
  ctx.fillRect(0, 0, 9, 9);
  ctx.fillStyle = '#000';
  ctx.fillRect(1, 1, 7, 7);

  // Original ArUco dictionary. Each row encodes two of the ten ID bits.
  const rows = [0b10000, 0b10111, 0b01001, 0b01110];
  ctx.fillStyle = '#fff';
  for (let y = 0; y < 5; y++) {
    const row = rows[(code >> (8 - 2 * y)) & 3];
    for (let x = 0; x < 5; x++) {
      if (row & (16 >> x)) ctx.fillRect(x + 2, y + 2, 1, 1);
    }
  }
  return tag;
}

export function makeTarget(id, imageElement) {
  const board = document.createElement('div');
  board.className = 'forma-target';
  board.style.cssText = 'position:relative;width:100%;aspect-ratio:1;isolation:isolate';
  Object.assign(imageElement.style, {
    position: 'absolute', inset: '0', width: '100%', height: '100%', objectFit: 'contain',
  });
  board.append(imageElement, ...pairs[id].map(makeTag));
  return board;
}

export function matchTarget(markers, lockedId) {
  const found = new Map(markers.map(marker => [marker.id, marker.corners]));
  let partial;
  for (const [id, codes] of Object.entries(pairs)) {
    const points = [];
    codes.forEach((code, index) => {
      const corners = found.get(code);
      if (!corners) return;
      const start = index ? edge - side : -edge;
      // Detector returns clockwise corners, rotated back to canonical top left.
      corners.forEach(({ x, y }, i) => points.push({
        x, y,
        right: start + (i === 1 || i === 2 ? side : 0),
        front: start + (i >= 2 ? side : 0),
      }));
    });
    if (points.length === 8) return { id, points };
    if (points.length && id === lockedId) partial = { id, points };
  }
  return partial;
}
