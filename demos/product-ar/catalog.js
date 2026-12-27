import * as THREE from 'three';
import { createModel, products } from './products.js';

// Orthographic stills leave both diagonal corners clear for the tracking tags.
const views = {
  halo: { width: 1.56, eye: [1.1, 0.55, 4], shadow: 0.22 },
  cove: { width: 1.92, eye: [2.4, 1.6, 4], shadow: 0.52, shift: 0.04 },
  reed: { width: 1.46, eye: [0.7, 0.85, 4], shadow: 0.24 },
};

function backdrop(ctx, view, base) {
  // Coordinates are fractions of the square photo.
  const horizon = base - 0.105;
  const wall = ctx.createLinearGradient(0, 0.3, 1, 0.65);
  wall.addColorStop(0, '#b8a18e');
  wall.addColorStop(0.65, '#e3ceba');
  wall.addColorStop(1, '#f4e3d2');
  ctx.fillStyle = wall;
  ctx.fillRect(0, 0, 1, 1);
  const floor = ctx.createLinearGradient(0, horizon, 0, 1);
  floor.addColorStop(0, '#d6beaa');
  floor.addColorStop(0.08, '#ebd6c3');
  floor.addColorStop(1, '#fff1df');
  ctx.fillStyle = floor;
  ctx.fillRect(0, horizon, 1, 1 - horizon);

  ctx.save();
  ctx.translate(0.5 - (view.shift ?? 0), base);
  ctx.scale(view.shadow / view.width, 0.033);
  const contact = ctx.createRadialGradient(0, 0, 0, 0, 0, 1.6);
  contact.addColorStop(0, '#2b190dc9');
  contact.addColorStop(0.6, '#2b190d63');
  contact.addColorStop(1, '#2b190d00');
  ctx.fillStyle = contact;
  ctx.fillRect(-1.6, -1.6, 3.2, 3.2);
  ctx.restore();
}

function photograph(renderer, id) {
  const view = views[id];
  const r = view.width / 2;
  const shift = (view.shift ?? 0) * view.width;
  const camera = new THREE.OrthographicCamera(-r + shift, r + shift, r, -r, 0.1, 10);
  camera.position.set(...view.eye);
  camera.position.y += 0.5;
  camera.lookAt(0, 0.5, 0);

  const scene = new THREE.Scene();
  const model = createModel(id);
  model.traverse(object => {
    if (object.isMesh) object.castShadow = object.receiveShadow = true;
  });
  const key = new THREE.DirectionalLight('#fff1df', 2.45);
  key.position.set(3.6, 4.5, 1.8);
  key.castShadow = true;
  Object.assign(key.shadow.camera, { left: -1.4, right: 1.4, top: 1.4, bottom: -1.4, near: 3, far: 9 });
  key.shadow.camera.updateProjectionMatrix();
  key.shadow.mapSize.set(1024, 1024);
  key.shadow.normalBias = 0.005;
  key.shadow.radius = 4;
  const rim = new THREE.DirectionalLight('#ffead9', 1.65);
  rim.position.set(-2, 2, -3);
  const floor = new THREE.Mesh(new THREE.PlaneGeometry(6, 6), new THREE.ShadowMaterial({
    opacity: 0.33, color: '#391802',
  }));
  floor.rotation.x = -Math.PI / 2;
  floor.receiveShadow = true;
  scene.add(model, floor, key, rim, new THREE.HemisphereLight('#fff8ee', '#d2ada1', 1.5));

  try {
    renderer.render(scene, camera);
    const canvas = document.createElement('canvas');
    canvas.width = canvas.height = renderer.domElement.width;
    const ctx = canvas.getContext('2d');
    ctx.scale(canvas.width, canvas.height);
    const origin = new THREE.Vector3().project(camera);
    backdrop(ctx, view, (1 - origin.y) / 2);
    ctx.drawImage(renderer.domElement, 0, 0, 1, 1);
    return canvas.toDataURL('image/jpeg', 0.94);
  } finally {
    const materials = new Set();
    scene.traverse(object => {
      if (!object.isMesh) return;
      object.geometry.dispose();
      materials.add(object.material);
    });
    materials.forEach(material => material.dispose());
    key.shadow.dispose();
  }
}

function studioPhotos() {
  const renderer = new THREE.WebGLRenderer({ alpha: true, antialias: true });
  try {
    renderer.setSize(896, 896, false);
    renderer.shadowMap.enabled = true;
    renderer.shadowMap.type = THREE.PCFShadowMap;
    return new Map(products.map(({ id }) => [id, photograph(renderer, id)]));
  } finally {
    renderer.dispose();
    renderer.forceContextLoss();
  }
}

function element(tag, style, text) {
  const node = document.createElement(tag);
  node.className = 'catalog-' + style;
  if (text) node.textContent = text;
  return node;
}

function button(style, text, action) {
  const node = element('button', style, text);
  node.type = 'button';
  node.addEventListener('click', action);
  return node;
}

export function mountCatalog(root, makeTarget, onBack) {
  const catalog = element('section', 'store');
  catalog.setAttribute('aria-label', 'Forma catalog');
  const header = element('header', 'header');
  const brand = element('div', 'brand', 'Forma');
  const panel = element('div', 'panel');
  let selected = null;
  let photos;
  const back = button('back', 'Back', () => {
    if (!selected) return onBack();
    const previous = selected;
    showList();
    panel.querySelector(`[data-product="${previous.id}"]`).focus();
  });
  header.append(brand, back);
  catalog.append(header, panel);
  root.append(catalog);

  function photo(product) {
    const image = element('img', 'photo');
    image.alt = `${product.name} ${product.type.toLowerCase()} in ${product.finish.toLowerCase()}`;
    image.src = photos.get(product.id);
    image.draggable = false;
    return image;
  }

  function showList() {
    selected = null;
    back.textContent = 'Back';
    const list = element('ul', 'list');
    for (const product of products) {
      const row = element('li', 'row');
      const open = button('open', '', () => showProduct(product));
      open.dataset.product = product.id;
      const label = element('span', 'label');
      label.append(element('strong', 'name', product.name), element('span', 'type', product.type));
      const thumbnail = photo(product);
      thumbnail.alt = '';
      open.append(thumbnail, label);
      row.append(open);
      list.append(row);
    }
    panel.replaceChildren(list, element('p', 'tip', 'Choose a piece to view it in AR on your other phone.'));
  }

  function showProduct(product) {
    const switching = selected !== null;
    selected = product;
    back.textContent = 'Collection';
    const detail = element('div', 'detail');
    const target = element('div', 'board');
    target.append(makeTarget(product.id, photo(product)));
    const info = element('div', 'info');
    const caption = element('div', 'caption');
    const title = element('h1', 'name', product.name);
    title.tabIndex = -1;
    const finish = element('span', 'finish', product.finish);
    finish.style.setProperty('--swatch', product.color);
    caption.append(title, element('span', 'type', product.type), finish);
    const choices = element('div', 'choices');
    choices.setAttribute('role', 'group');
    choices.setAttribute('aria-label', 'Switch product');
    for (const item of products) {
      const toggle = button('choice', item.name, () => {
        if (item !== selected) showProduct(item);
      });
      toggle.setAttribute('aria-pressed', String(item === selected));
      const thumbnail = photo(item);
      thumbnail.alt = '';
      toggle.prepend(thumbnail);
      choices.append(toggle);
    }
    info.append(caption, element('p', 'tip', 'Keep both markers in view of the other phone’s camera.'), choices);
    detail.append(target, info);
    panel.replaceChildren(detail);
    catalog.scrollTop = 0;
    const focus = switching ? choices.querySelector('[aria-pressed="true"]') : title;
    focus.focus({ preventScroll: true });
  }

  const pending = element('p', 'tip', 'Preparing the collection…');
  pending.setAttribute('role', 'status');
  panel.append(pending);
  const frame = requestAnimationFrame(() => {
    try {
      photos = studioPhotos();
      showList();
    } catch (error) {
      pending.textContent = 'Couldn’t render the product photos. Open the catalog in a browser with WebGL 2 enabled.';
      console.error(error);
    }
  });

  return () => {
    cancelAnimationFrame(frame);
    photos?.clear();
    catalog.remove();
  };
}
