import { makeTarget } from './target.js';

const root = document.getElementById('app');
const chooser = root.firstElementChild;
let cleanup;
let revision = 0;

function reset() {
  revision++;
  cleanup?.();
  cleanup = null;
  root.replaceChildren();
}

function home() {
  history.replaceState(null, '', location.pathname + location.search);
  showRole();
}

async function showRole() {
  reset();
  const current = revision;
  const role = location.hash;
  window.scrollTo(0, 0);
  if (role !== '#catalog' && role !== '#viewer') {
    root.append(chooser);
    return;
  }
  root.innerHTML = '<div class="role-message" role="status">Opening Forma…<a href="#">Back to roles</a></div>';
  try {
    const module = await (role === '#catalog' ? import('./catalog.js') : import('./viewer.js'));
    if (revision !== current) return;
    root.replaceChildren();
    cleanup = role === '#catalog'
      ? module.mountCatalog(root, makeTarget, home)
      : module.mountViewer(root, home);
  } catch (error) {
    if (revision !== current) return;
    console.error(error);
    root.innerHTML = `
      <section class="role-message">
        <h1>Couldn’t open this view</h1>
        <p>Check your connection and reload in a browser with WebGL 2 support.</p>
        <a href="#">Back to roles</a>
      </section>`;
  }
}

window.addEventListener('hashchange', showRole);
window.addEventListener('pagehide', reset);
window.addEventListener('pageshow', event => { if (event.persisted) showRole(); });
showRole();
