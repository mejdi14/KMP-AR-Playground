import * as THREE from 'three';
import { products, createModel } from './products.js';
import { matchTarget } from './target.js';
import { estimatePose } from './pose.js';

function contactShadow() {
  const tile = document.createElement('canvas');
  tile.width = tile.height = 128;
  const ctx = tile.getContext('2d');
  const gradient = ctx.createRadialGradient(64, 64, 0, 64, 64, 64);
  gradient.addColorStop(0, 'rgba(27, 16, 7, .52)');
  gradient.addColorStop(.4, 'rgba(27, 16, 7, .30)');
  gradient.addColorStop(1, 'rgba(27, 16, 7, 0)');
  ctx.fillStyle = gradient;
  ctx.fillRect(0, 0, 128, 128);
  const shadow = new THREE.Mesh(
    new THREE.PlaneGeometry(1, 1),
    new THREE.MeshBasicMaterial({ map: new THREE.CanvasTexture(tile), transparent: true, depthWrite: false }),
  );
  shadow.rotation.x = -Math.PI / 2;
  return shadow;
}

function disposeTree(group) {
  const materials = new Set();
  const geometries = new Set();
  group.traverse(object => {
    if (!object.isMesh) return;
    geometries.add(object.geometry);
    for (const material of [object.material].flat()) materials.add(material);
  });
  geometries.forEach(geometry => geometry.dispose());
  materials.forEach(material => {
    material.map?.dispose();
    material.dispose();
  });
}

function track(video, canvas, report, fail) {
  const renderer = new THREE.WebGLRenderer({ canvas, alpha: true, antialias: true });
  const scene = new THREE.Scene();
  const camera = new THREE.PerspectiveCamera(50, 1, 0.01, 100);
  const board = new THREE.Group();
  const shadow = contactShadow();
  const display = new THREE.Group();
  display.scale.setScalar(0.64);
  display.position.y = 0.085;
  board.add(shadow, display);
  const key = new THREE.DirectionalLight(0xfff1df, 2.45);
  key.position.set(3.6, 4.5, 1.8);
  const rim = new THREE.DirectionalLight(0xffead9, 1.65);
  rim.position.set(-2, 2, -3);
  // Match the catalog studio and keep both lights aimed at the board.
  board.add(key, rim, key.target, rim.target);
  scene.add(board, new THREE.HemisphereLight(0xfff8ee, 0xd2ada1, 1.5));

  const buffer = document.createElement('canvas');
  const context = buffer.getContext('2d', { willReadFrequently: true });
  let worker;
  let revision = 0;
  let focal, crop, busy = false;
  let productId, lastSeen, lastPair;
  let animation, sampledAt = -Infinity, videoTime = -1;
  let active = true;

  function lost() {
    board.visible = false;
    canvas.style.opacity = '0';
    report('Frame both black squares on the other phone. Move closer if needed.');
  }

  function resize() {
    const { clientWidth: width, clientHeight: height } = canvas;
    const { videoWidth: w, videoHeight: h } = video;
    revision++;
    crop = null;
    lost();
    if (!width || !height || !w || !h) return;
    renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
    renderer.setSize(width, height, false);

    // Reproduce the centered object-fit: cover crop exactly in the detector.
    const cover = Math.max(width / w, height / h);
    const sw = width / cover, sh = height / cover;
    crop = [(w - sw) / 2, (h - sh) / 2, sw, sh];
    const sample = Math.min(1, 840 / Math.max(sw, sh));
    buffer.width = Math.round(sw * sample);
    buffer.height = Math.round(sh * sample);
    // MediaStream does not generally expose calibrated intrinsics. Assume
    // about 60 degrees along the long sensor axis, then account for cropping.
    focal = Math.max(w, h) * sample / (2 * Math.tan(Math.PI / 6));
    camera.fov = THREE.MathUtils.radToDeg(2 * Math.atan(buffer.height / (2 * focal)));
    camera.aspect = width / height;
    camera.updateProjectionMatrix();
  }

  function update({ data }) {
    busy = false;
    if (!active || data.revision !== revision) return;
    const now = performance.now();
    const target = matchTarget(data.markers, board.visible ? productId : null);
    if (!target || (target.points.length === 4 && now - lastPair > 450)) return;
    const pose = estimatePose(target.points, buffer.width, buffer.height, focal, board.quaternion);
    if (!pose) return;

    const continuing = board.visible && productId === target.id;
    if (productId !== target.id) {
      disposeTree(display);
      display.clear();
      display.add(createModel(target.id));
      shadow.scale.setScalar(target.id === 'cove' ? 0.88 : 0.6);
      productId = target.id;
    }
    if (!continuing) {
      board.position.copy(pose.position);
      board.quaternion.copy(pose.rotation);
      report(products.find(item => item.id === productId).name, true);
    } else {
      const dt = now - lastSeen;
      board.position.lerp(pose.position, 1 - Math.exp(-dt / 42));
      board.quaternion.slerp(pose.rotation, 1 - Math.exp(-dt / 85));
    }
    if (target.points.length === 8) lastPair = now;
    lastSeen = now;
    board.visible = true;
    canvas.style.opacity = '1';
    renderer.render(scene, camera);
  }

  function frame(now) {
    if (!active) return;
    animation = requestAnimationFrame(frame);
    if (board.visible && now - lastSeen > 240) lost();
    if (busy || !crop || video.readyState < 2 || now - sampledAt < 40 || video.currentTime === videoTime) return;
    sampledAt = now;
    videoTime = video.currentTime;
    const { width, height } = buffer;
    context.drawImage(video, ...crop, 0, 0, width, height);
    const image = context.getImageData(0, 0, width, height);
    busy = true;
    worker.postMessage({ frame: image, revision }, [image.data.buffer]);
  }

  const observer = new ResizeObserver(resize);
  function stop() {
    active = false;
    cancelAnimationFrame(animation);
    observer.disconnect();
    video.removeEventListener('resize', resize);
    worker?.terminate();
    disposeTree(board);
    renderer.dispose();
    renderer.forceContextLoss();
  }
  try {
    worker = new Worker(new URL('./detector.js', import.meta.url));
    worker.onmessage = update;
    worker.onerror = () => fail('Couldn’t load the scanner. Check your internet connection and try again.');
    observer.observe(canvas);
    video.addEventListener('resize', resize);
    resize();
    animation = requestAnimationFrame(frame);
    return stop;
  } catch (error) {
    stop();
    throw error;
  }
}

export function mountViewer(root, onBack) {
  root.innerHTML = `
    <section class="viewer" aria-label="AR camera">
      <video autoplay muted playsinline aria-label="Live camera"></video>
      <header>
        <div class="wordmark">Forma<span>.</span></div>
        <button type="button">Close</button>
      </header>
      <div class="camera-info">
        <p role="status"></p>
        <button type="button" hidden>Try again</button>
      </div>
    </section>`;
  const view = root.firstElementChild;
  const video = view.querySelector('video');
  const message = view.querySelector('p');
  const retry = view.querySelector('.camera-info button');
  view.querySelector('header button').onclick = onBack;

  let generation = 0;
  let stopTracking;
  function report(text, locked = false) {
    view.toggleAttribute('data-locked', locked);
    message.textContent = text;
  }

  function stop() {
    generation++;
    stopTracking?.();
    stopTracking = null;
    view.querySelector('canvas')?.remove();
    video.srcObject?.getTracks().forEach(track => track.stop());
    video.srcObject = null;
  }

  function fail(text) {
    stop();
    retry.textContent = 'Try again';
    retry.hidden = false;
    report(text);
  }

  async function start() {
    stop();
    const current = generation;
    retry.hidden = true;
    if (!window.isSecureContext) return report('Open this page over HTTPS to use the camera.');
    if (!navigator.mediaDevices?.getUserMedia) return report('Open this page in a browser with camera access.');
    report('Allow camera access to scan the product photo.');
    try {
      const stream = await navigator.mediaDevices.getUserMedia({
        audio: false,
        video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 }, height: { ideal: 720 } },
      });
      if (current !== generation) {
        stream.getTracks().forEach(track => track.stop());
        return;
      }
      stream.getVideoTracks()[0].onended = () => {
        if (current === generation) fail('The camera stopped. Close any other camera apps and try again.');
      };
      video.srcObject = stream;
      await video.play();
      if (current !== generation) return;
      // Start with a fresh context even if the previous one was lost.
      const canvas = document.createElement('canvas');
      canvas.setAttribute('aria-hidden', 'true');
      video.after(canvas);
      canvas.addEventListener('webglcontextlost', () => {
        if (current === generation) fail('3D rendering stopped. Try starting the camera again.');
      }, { once: true });
      stopTracking = track(video, canvas, report, text => {
        if (current === generation) fail(text);
      });
    } catch (error) {
      if (current !== generation) return;
      if (error.name === 'NotAllowedError' || error.name === 'SecurityError') {
        fail('Allow camera access for this site in your browser settings, then try again.');
      } else if (error.name === 'NotFoundError') {
        fail('No camera found. Try a phone with a rear camera.');
      } else if (video.srcObject && !video.paused) {
        fail('Couldn’t start 3D tracking. Try a browser with WebGL 2 support.');
      } else {
        fail('Couldn’t open the camera. Close other camera apps and try again.');
      }
    }
  }

  function pause() {
    if (document.hidden) {
      fail('Camera paused.');
      retry.textContent = 'Resume camera';
    }
  }
  retry.onclick = start;
  document.addEventListener('visibilitychange', pause);
  if (document.hidden) pause();
  else start();
  return () => {
    document.removeEventListener('visibilitychange', pause);
    stop();
  };
}
