// SolarClean-MAS — vue 3D animée (Three.js).
// Deux sources de données : EN DIRECT (agent Viewer3DAgent, /api/state) ou REPLAY (fichier JSON enregistré).
import * as THREE from 'three';
import { OrbitControls } from 'three/addons/OrbitControls.js';

/* ------------------------------------------------------------------ constantes */
const STATE_COLOR = { IDLE: '#8aa0b4', TO_TASK: '#ff9f43', CLEANING: '#00d2d3', NEED_DOCK: '#ee5253',
  TO_DOCK: '#ee5253', DOCKED: '#10ac84', HOLD: '#c8d6e5', CRASHED: '#2b2b2b' };
const STATE_FR = { IDLE: 'au repos', TO_TASK: 'en route', CLEANING: 'nettoie', NEED_DOCK: 'cherche une station',
  TO_DOCK: 'vers la station', DOCKED: 'en recharge', HOLD: "à l'abri", CRASHED: 'en panne' };
const WEATHER_FR = { CLEAR: 'Ciel clair', SANDSTORM: 'Tempête de sable', GUST: 'Rafales de vent', SNOWFALL: 'Chute de neige',
  FOG: 'Brouillard', BIRDS: "Passage d'oiseaux" };
const HAZARD = new Set(['SANDSTORM', 'GUST', 'SNOWFALL', 'FOG']);
const ENV_STYLE = {
  DESERT:   { ground: 0xe2c48f, dirty: 0xa47a3c, sky: 0x8fc6ef, fog: 0xe9d3a8 },
  CSP:      { ground: 0xe6c690, dirty: 0xa47a3c, sky: 0x8fc6ef, fog: 0xe9d3a8 },
  COASTAL:  { ground: 0xd9cfb0, dirty: 0xd8d8cc, sky: 0x9fd0f0, fog: 0xcfe3ee },
  URBAN:    { ground: 0x8d9299, dirty: 0x6b5b45, sky: 0xa9c4dd, fog: 0xc9d3dc },
  SNOW:     { ground: 0xf1f5f9, dirty: 0xf8fbff, sky: 0xb9d4ea, fog: 0xe7eef5 },
  MOUNTAIN: { ground: 0x7d9a5c, dirty: 0x8f7a4f, sky: 0xa3cbe8, fog: 0xd4dfe6 },
};
const CLEAN_PANEL = new THREE.Color(0x1d3f78);

/* ------------------------------------------------------------------ rendu */
const container = document.getElementById('scene');
const renderer = new THREE.WebGLRenderer({ antialias: true, preserveDrawingBuffer: true });
renderer.setPixelRatio(Math.min(2, window.devicePixelRatio));
renderer.setSize(window.innerWidth, window.innerHeight);
renderer.shadowMap.enabled = true;
renderer.shadowMap.type = THREE.PCFSoftShadowMap;
container.appendChild(renderer.domElement);
const scene = new THREE.Scene();
const camera = new THREE.PerspectiveCamera(45, window.innerWidth / window.innerHeight, 0.1, 400);
const controls = new OrbitControls(camera, renderer.domElement);
controls.enableDamping = true;
controls.maxPolarAngle = Math.PI * 0.49;
window.addEventListener('resize', () => {
  camera.aspect = window.innerWidth / window.innerHeight;
  camera.updateProjectionMatrix();
  renderer.setSize(window.innerWidth, window.innerHeight);
});

const hemi = new THREE.HemisphereLight(0xdfefff, 0x6b5a3a, 0.9);
scene.add(hemi);
const sun = new THREE.DirectionalLight(0xffffff, 2.2);
sun.castShadow = true;
sun.shadow.mapSize.set(2048, 2048);
Object.assign(sun.shadow.camera, { left: -22, right: 22, top: 22, bottom: -22, near: 1, far: 120 });
scene.add(sun, sun.target);

/* ------------------------------------------------------------------ état global */
let MAP = null, W = 0, H = 0, envKey = 'DESERT', style = ENV_STYLE.DESERT;
const stringMat = {};          // id -> matériau (panneaux / miroirs)
const stringCenter = {};       // id -> Vector3 (centre de la chaîne)
const heliostats = [];         // {pivot, pos}
const beams = {};              // id -> Line
const drones = {};             // nom -> objet 3D + état d'animation
let tower = null, receiverGlow = null, storageFill = null;
let weatherFx = null, birds = null;
let followName = '';

const groundH = (x, y) => {
  if (envKey !== 'MOUNTAIN') return 0;
  return Math.floor((H - 1 - y) / 3) * 0.8; // terrasses : chaque groupe de rangées est plus haut
};
const cellCenter = (x, y, dy = 0) => new THREE.Vector3(x + 0.5, groundH(x, y) + dy, y + 0.5);

/* ------------------------------------------------------------------ construction de la scène */
function buildScene(map) {
  MAP = map; W = map.width; H = map.height; envKey = map.env; style = ENV_STYLE[envKey] || ENV_STYLE.DESERT;
  document.getElementById('envLabel').textContent = map.envLabel;
  document.getElementById('envDesc').textContent = map.envDescription;
  scene.fog = new THREE.FogExp2(style.fog, 0.006);

  // sol étendu + décor
  const outer = new THREE.Mesh(new THREE.PlaneGeometry(240, 240),
    new THREE.MeshStandardMaterial({ color: envKey === 'URBAN' ? 0x4d545c : style.ground, roughness: 1 }));
  outer.rotation.x = -Math.PI / 2;
  outer.position.set(W / 2, envKey === 'URBAN' ? -6 : -0.02, H / 2);
  outer.receiveShadow = true;
  scene.add(outer);
  buildDecor();

  // cases de la grille (terrain, terrasses, toiture)
  const cellGeo = new THREE.BoxGeometry(1, 1, 1);
  const groundMat = new THREE.MeshStandardMaterial({ color: style.ground, roughness: 0.95 });
  const tiles = new THREE.InstancedMesh(cellGeo, groundMat, W * H);
  const m4 = new THREE.Matrix4();
  let k = 0;
  for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) {
    const h = groundH(x, y) + 0.05;
    const base = envKey === 'URBAN' ? 0.6 : 0;
    m4.compose(new THREE.Vector3(x + 0.5, (h - base) / 2 - 0.0, y + 0.5), new THREE.Quaternion(),
      new THREE.Vector3(1, Math.max(0.05, h + base), 1));
    tiles.setMatrixAt(k++, m4);
  }
  tiles.receiveShadow = true;
  scene.add(tiles);

  // lignes de couloirs (repères visuels)
  const corridorMat = new THREE.MeshBasicMaterial({ color: 0xffffff, transparent: true, opacity: 0.12 });
  for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) {
    if (MAP.rows[y][x] !== '.' ) continue;
    const dot = new THREE.Mesh(new THREE.CircleGeometry(0.05, 8), corridorMat);
    dot.rotation.x = -Math.PI / 2;
    dot.position.copy(cellCenter(x, y, 0.07));
    scene.add(dot);
  }

  // chaînes de panneaux : un matériau par chaîne (sa couleur suit la salissure)
  const cellToString = {};
  for (const s of map.strings) {
    const [sx, sy] = s.service;
    const mat = envKey === 'CSP'
      ? new THREE.MeshStandardMaterial({ color: 0xdfe8f0, metalness: 0.35, roughness: 0.18, emissive: 0x9fc8ff, emissiveIntensity: 0.25 })
      : new THREE.MeshStandardMaterial({ color: CLEAN_PANEL, metalness: 0.35, roughness: 0.35 });
    stringMat[s.id] = mat;
    stringCenter[s.id] = cellCenter(sx, sy + 1.5, 0.6);
    for (let dx = -1; dx <= 1; dx++) for (let dy = 1; dy <= 2; dy++) cellToString[(sx + dx) + ',' + (sy + dy)] = s.id;
  }
  for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) {
    const c = MAP.rows[y][x];
    if (c === 'S') addPanel(x, y, stringMat[cellToString[x + ',' + y]] || stringMat[map.strings[0].id]);
    else if (c === 'D') addDock(x, y);
    else if (c === 'P') addPad(x, y);
    else if (c === 'O') addObstacle(x, y);
    else if (c === '#') addBorder(x, y);
  }
  if (map.tower) addTower(map.tower[0], map.tower[1]);
  weatherFx = makeWeather();
  birds = makeBirds();
  setCamera('overview', true);
}

function addPanel(x, y, mat) {
  const base = cellCenter(x, y);
  if (envKey === 'CSP') {
    // héliostat : poteau + miroir orientable qui suit le soleil
    const pole = new THREE.Mesh(new THREE.CylinderGeometry(0.04, 0.05, 0.55, 6),
      new THREE.MeshStandardMaterial({ color: 0x7c7c7c }));
    pole.position.set(base.x, base.y + 0.3, base.z);
    pole.castShadow = true;
    const pivot = new THREE.Group();
    pivot.position.set(base.x, base.y + 0.6, base.z);
    const mirror = new THREE.Mesh(new THREE.BoxGeometry(0.82, 0.03, 0.82), mat);
    mirror.castShadow = true;
    pivot.add(mirror);
    scene.add(pole, pivot);
    heliostats.push({ pivot, pos: pivot.position.clone() });
    return;
  }
  const g = new THREE.Group();
  const slab = new THREE.Mesh(new THREE.BoxGeometry(0.94, 0.05, 0.94), mat);
  slab.rotation.x = 0.42; // inclinaison vers le sud (+z)
  slab.position.y = 0.45;
  slab.castShadow = true;
  slab.receiveShadow = true;
  const frame = new THREE.Mesh(new THREE.BoxGeometry(0.08, 0.4, 0.08), new THREE.MeshStandardMaterial({ color: 0x8c8c8c }));
  frame.position.y = 0.2;
  g.add(slab, frame);
  g.position.copy(base);
  scene.add(g);
}

function addDock(x, y) {
  const p = cellCenter(x, y);
  const pad = new THREE.Mesh(new THREE.CylinderGeometry(0.48, 0.5, 0.08, 24), new THREE.MeshStandardMaterial({ color: 0x1e8449 }));
  pad.position.set(p.x, p.y + 0.06, p.z);
  pad.receiveShadow = true;
  const cross = new THREE.Mesh(new THREE.BoxGeometry(0.6, 0.02, 0.12), new THREE.MeshStandardMaterial({ color: 0xffffff, emissive: 0x88ff99, emissiveIntensity: 0.6 }));
  cross.position.set(p.x, p.y + 0.11, p.z);
  const cross2 = cross.clone(); cross2.rotation.y = Math.PI / 2;
  const post = new THREE.Mesh(new THREE.CylinderGeometry(0.04, 0.04, 1.2, 6), new THREE.MeshStandardMaterial({ color: 0x555555 }));
  post.position.set(p.x + 0.42, p.y + 0.6, p.z - 0.42);
  const lamp = new THREE.Mesh(new THREE.SphereGeometry(0.09, 10, 8), new THREE.MeshStandardMaterial({ color: 0x55ff88, emissive: 0x33ff66, emissiveIntensity: 1.5 }));
  lamp.position.set(p.x + 0.42, p.y + 1.25, p.z - 0.42);
  scene.add(pad, cross, cross2, post, lamp);
}

function addPad(x, y) {
  const p = cellCenter(x, y);
  const ring = new THREE.Mesh(new THREE.RingGeometry(0.28, 0.36, 24), new THREE.MeshBasicMaterial({ color: 0xffffff, transparent: true, opacity: 0.5 }));
  ring.rotation.x = -Math.PI / 2;
  ring.position.set(p.x, p.y + 0.08, p.z);
  scene.add(ring);
}

function addObstacle(x, y) {
  const p = cellCenter(x, y);
  let m;
  if (envKey === 'URBAN') {
    if ((x + y) % 2 === 0) { // antenne + parabole
      m = new THREE.Group();
      const mast = new THREE.Mesh(new THREE.CylinderGeometry(0.04, 0.05, 1.6, 6), new THREE.MeshStandardMaterial({ color: 0xb0b0b0 }));
      mast.position.y = 0.8;
      const dish = new THREE.Mesh(new THREE.SphereGeometry(0.25, 12, 8, 0, Math.PI * 2, 0, Math.PI / 3), new THREE.MeshStandardMaterial({ color: 0xeeeeee, side: THREE.DoubleSide }));
      dish.position.y = 1.2; dish.rotation.x = -1.1;
      m.add(mast, dish);
    } else { // climatiseur / cheminée
      m = new THREE.Mesh(new THREE.BoxGeometry(0.75, 0.7, 0.75), new THREE.MeshStandardMaterial({ color: 0xa3a7ad }));
      m.position.y = 0.35;
    }
  } else {
    m = new THREE.Mesh(new THREE.DodecahedronGeometry(0.45, 0), new THREE.MeshStandardMaterial({ color: envKey === 'SNOW' ? 0xdde6ee : 0x8a8178, flatShading: true }));
    m.position.y = 0.3; m.rotation.set(x, y, 0);
  }
  m.traverse((o) => { o.castShadow = true; });
  const g = new THREE.Group(); g.add(m); g.position.copy(p);
  scene.add(g);
}

function addBorder(x, y) {
  if (envKey !== 'URBAN') return; // parapet seulement sur le toit
  const h = envKey === 'URBAN' ? 0.45 : 0.18;
  const b = new THREE.Mesh(new THREE.BoxGeometry(1, h, 1), new THREE.MeshStandardMaterial({ color: envKey === 'URBAN' ? 0x6f757c : 0xb9a37a }));
  b.position.copy(cellCenter(x, y, h / 2 + 0.05));
  b.receiveShadow = true;
  scene.add(b);
}

function addTower(tx, ty) {
  const p = new THREE.Vector3(tx + 0.5, 0, ty + 0.5);
  const shaft = new THREE.Mesh(new THREE.CylinderGeometry(0.75, 1.15, 8, 24), new THREE.MeshStandardMaterial({ color: 0xd8d2c6, roughness: 0.8 }));
  shaft.position.set(p.x, 4, p.z);
  shaft.castShadow = true;
  const receiver = new THREE.Mesh(new THREE.CylinderGeometry(0.85, 0.85, 1.2, 24),
    new THREE.MeshStandardMaterial({ color: 0x222222, emissive: 0xffaa33, emissiveIntensity: 1 }));
  receiver.position.set(p.x, 8.6, p.z);
  const cap = new THREE.Mesh(new THREE.ConeGeometry(0.7, 0.6, 24), new THREE.MeshStandardMaterial({ color: 0x999999 }));
  cap.position.set(p.x, 9.5, p.z);
  scene.add(shaft, receiver, cap);
  tower = { pos: new THREE.Vector3(p.x, 8.6, p.z), receiver };
  // halo du récepteur (sprite additif)
  const c = document.createElement('canvas'); c.width = c.height = 128;
  const g = c.getContext('2d');
  const grd = g.createRadialGradient(64, 64, 4, 64, 64, 64);
  grd.addColorStop(0, 'rgba(255,255,230,1)'); grd.addColorStop(0.3, 'rgba(255,190,80,.7)'); grd.addColorStop(1, 'rgba(255,120,0,0)');
  g.fillStyle = grd; g.fillRect(0, 0, 128, 128);
  receiverGlow = new THREE.Sprite(new THREE.SpriteMaterial({ map: new THREE.CanvasTexture(c), blending: THREE.AdditiveBlending, depthWrite: false, transparent: true }));
  receiverGlow.position.copy(tower.pos);
  scene.add(receiverGlow);
  // rayons concentrés : un faisceau par chaîne de miroirs
  for (const s of MAP.strings) {
    const geo = new THREE.BufferGeometry().setFromPoints([stringCenter[s.id], tower.pos]);
    const line = new THREE.Line(geo, new THREE.LineBasicMaterial({ color: 0xfff1b0, transparent: true, opacity: 0.4, blending: THREE.AdditiveBlending, depthWrite: false }));
    beams[s.id] = line;
    scene.add(line);
  }
  // cuves de sels fondus + bâtiment turbine (hors de la grille)
  const tankMat = new THREE.MeshStandardMaterial({ color: 0xbfc5cc, transparent: true, opacity: 0.35 });
  const tank = new THREE.Mesh(new THREE.CylinderGeometry(1.3, 1.3, 3, 28), tankMat);
  tank.position.set(W + 2.5, 1.5, H - 4);
  storageFill = new THREE.Mesh(new THREE.CylinderGeometry(1.2, 1.2, 1, 28), new THREE.MeshStandardMaterial({ color: 0xff6a00, emissive: 0xff3d00, emissiveIntensity: 0.6 }));
  storageFill.position.set(W + 2.5, 0.5, H - 4);
  const coldTank = new THREE.Mesh(new THREE.CylinderGeometry(1.1, 1.1, 2.4, 28), new THREE.MeshStandardMaterial({ color: 0x7f8c99 }));
  coldTank.position.set(W + 2.5, 1.2, H - 8);
  const turbine = new THREE.Mesh(new THREE.BoxGeometry(2.4, 1.8, 3), new THREE.MeshStandardMaterial({ color: 0x9aa3ab }));
  turbine.position.set(W + 5.5, 0.9, H - 6);
  const stack = new THREE.Mesh(new THREE.CylinderGeometry(0.25, 0.3, 3, 10), new THREE.MeshStandardMaterial({ color: 0x777777 }));
  stack.position.set(W + 6.3, 2.5, H - 7);
  [tank, coldTank, turbine, stack, storageFill].forEach((o) => { o.castShadow = true; scene.add(o); });
}

function buildDecor() {
  const rnd = mulberry32(7);
  if (envKey === 'URBAN') {
    for (let i = 0; i < 46; i++) { // immeubles autour du toit
      const w = 3 + rnd() * 5, d = 3 + rnd() * 5, h = 4 + rnd() * 18;
      const ang = rnd() * Math.PI * 2, r = 22 + rnd() * 30;
      const b = new THREE.Mesh(new THREE.BoxGeometry(w, h, d), new THREE.MeshStandardMaterial({ color: new THREE.Color().setHSL(0.6, 0.06, 0.45 + rnd() * 0.25) }));
      b.position.set(W / 2 + Math.cos(ang) * r, -6 + h / 2, H / 2 + Math.sin(ang) * r);
      scene.add(b);
    }
    const walls = new THREE.Mesh(new THREE.BoxGeometry(W, 6, H), new THREE.MeshStandardMaterial({ color: 0x9aa0a8 }));
    walls.position.set(W / 2, -3, H / 2);
    scene.add(walls);
  } else if (envKey === 'COASTAL') {
    const sea = new THREE.Mesh(new THREE.PlaneGeometry(240, 90), new THREE.MeshStandardMaterial({ color: 0x2a7fb8, metalness: 0.2, roughness: 0.25, transparent: true, opacity: 0.95 }));
    sea.rotation.x = -Math.PI / 2; sea.position.set(W / 2, 0.01, -48);
    sea.userData.sea = true;
    scene.add(sea);
  } else {
    const n = envKey === 'DESERT' || envKey === 'CSP' ? 26 : 30;
    for (let i = 0; i < n; i++) { // dunes ou montagnes
      const ang = rnd() * Math.PI * 2, r = 34 + rnd() * 40;
      let m;
      if (envKey === 'DESERT' || envKey === 'CSP') {
        m = new THREE.Mesh(new THREE.SphereGeometry(6 + rnd() * 8, 16, 10), new THREE.MeshStandardMaterial({ color: 0xe0bd82, roughness: 1 }));
        m.scale.y = 0.18 + rnd() * 0.12;
      } else {
        const hh = 12 + rnd() * 22;
        m = new THREE.Mesh(new THREE.ConeGeometry(8 + rnd() * 10, hh, 7), new THREE.MeshStandardMaterial({
          color: envKey === 'SNOW' ? 0xf4f8fb : 0x6f8763, flatShading: true }));
        m.position.y = hh / 2;
      }
      m.position.x = W / 2 + Math.cos(ang) * r; m.position.z = H / 2 + Math.sin(ang) * r;
      scene.add(m);
    }
  }
}

/* ------------------------------------------------------------------ drones */
function makeLabelTexture() {
  const c = document.createElement('canvas'); c.width = 160; c.height = 56;
  return { canvas: c, tex: new THREE.CanvasTexture(c) };
}
function drawLabel(d) {
  const g = d.label.canvas.getContext('2d');
  g.clearRect(0, 0, 160, 56);
  g.fillStyle = 'rgba(10,18,28,.75)'; roundRect(g, 4, 4, 152, 48, 10); g.fill();
  g.fillStyle = '#fff'; g.font = 'bold 18px sans-serif'; g.fillText(d.name.replace('drone', 'Drone '), 12, 24);
  g.fillStyle = STATE_COLOR[d.state] || '#aaa'; g.beginPath(); g.arc(140, 18, 6, 0, 7); g.fill();
  const bat = Math.max(0, Math.min(1, d.battery / 150));
  g.fillStyle = 'rgba(255,255,255,.2)'; g.fillRect(12, 32, 136, 6);
  g.fillStyle = bat < 0.25 ? '#ff5e57' : '#2ecc71'; g.fillRect(12, 32, 136 * bat, 6);
  const w = Math.max(0, Math.min(1, d.water / 24));
  g.fillStyle = 'rgba(255,255,255,.2)'; g.fillRect(12, 41, 136, 5);
  g.fillStyle = '#4fc3f7'; g.fillRect(12, 41, 136 * w, 5);
  d.label.tex.needsUpdate = true;
}
function roundRect(g, x, y, w, h, r) { g.beginPath(); g.moveTo(x + r, y); g.arcTo(x + w, y, x + w, y + h, r); g.arcTo(x + w, y + h, x, y + h, r); g.arcTo(x, y + h, x, y, r); g.arcTo(x, y, x + w, y, r); g.closePath(); }

function makeDrone(name) {
  const root = new THREE.Group();
  const bodyMat = new THREE.MeshStandardMaterial({ color: 0xf2f4f6, roughness: 0.4, metalness: 0.2 });
  const body = new THREE.Mesh(new THREE.BoxGeometry(0.34, 0.12, 0.34), bodyMat);
  const armMat = new THREE.MeshStandardMaterial({ color: 0x2d3436 });
  const arm1 = new THREE.Mesh(new THREE.BoxGeometry(0.9, 0.03, 0.05), armMat); arm1.rotation.y = Math.PI / 4;
  const arm2 = arm1.clone(); arm2.rotation.y = -Math.PI / 4;
  const tank = new THREE.Mesh(new THREE.CylinderGeometry(0.09, 0.09, 0.2, 12), new THREE.MeshStandardMaterial({ color: 0x4fc3f7, transparent: true, opacity: 0.8 }));
  tank.rotation.z = Math.PI / 2; tank.position.y = -0.11;
  const led = new THREE.Mesh(new THREE.SphereGeometry(0.06, 10, 8), new THREE.MeshStandardMaterial({ color: 0xffffff, emissive: 0xffffff, emissiveIntensity: 1.4 }));
  led.position.set(0, 0.08, 0.16);
  root.add(body, arm1, arm2, tank, led);
  const rotors = [];
  const rotorMat = new THREE.MeshStandardMaterial({ color: 0x111111, transparent: true, opacity: 0.55 });
  for (const [dx, dz] of [[0.32, 0.32], [-0.32, 0.32], [0.32, -0.32], [-0.32, -0.32]]) {
    const hub = new THREE.Group(); hub.position.set(dx, 0.06, dz);
    const blade = new THREE.Mesh(new THREE.BoxGeometry(0.36, 0.01, 0.04), rotorMat);
    const blade2 = blade.clone(); blade2.rotation.y = Math.PI / 2;
    const ring = new THREE.Mesh(new THREE.TorusGeometry(0.2, 0.012, 6, 24), armMat); ring.rotation.x = Math.PI / 2;
    hub.add(blade, blade2, ring); root.add(hub); rotors.push(hub);
  }
  root.traverse((o) => { if (o.isMesh) o.castShadow = true; });
  // jet d'eau pendant le nettoyage
  const N = 60, pos = new Float32Array(N * 3), seeds = new Float32Array(N);
  for (let i = 0; i < N; i++) seeds[i] = Math.random();
  const sprayGeo = new THREE.BufferGeometry(); sprayGeo.setAttribute('position', new THREE.BufferAttribute(pos, 3));
  const spray = new THREE.Points(sprayGeo, new THREE.PointsMaterial({ color: 0x9fe3ff, size: 0.07, transparent: true, opacity: 0.85, depthWrite: false }));
  spray.visible = false;
  scene.add(spray);
  // étiquette + jauges
  const label = makeLabelTexture();
  const sprite = new THREE.Sprite(new THREE.SpriteMaterial({ map: label.tex, depthTest: false, transparent: true }));
  sprite.scale.set(1.5, 0.52, 1); sprite.renderOrder = 10;
  scene.add(root, sprite);
  // anneau rouge quand le drone est bloqué
  const alert = new THREE.Mesh(new THREE.RingGeometry(0.45, 0.55, 28), new THREE.MeshBasicMaterial({ color: 0xff3b30, transparent: true, opacity: 0.0, side: THREE.DoubleSide }));
  alert.rotation.x = -Math.PI / 2; scene.add(alert);
  const d = { name, root, rotors, led, spray, seeds, sprite, label, alert,
    from: new THREE.Vector3(), to: new THREE.Vector3(), cur: new THREE.Vector3(), alt: 1.6, yaw: 0,
    state: 'IDLE', battery: 150, water: 24, airborne: true, task: '', blockedBy: '', key: '' };
  drones[name] = d;
  const opt = document.createElement('option'); opt.value = name; opt.textContent = name.replace('drone', 'Drone ');
  document.getElementById('camFollow').appendChild(opt);
  return d;
}

/* ------------------------------------------------------------------ météo animée */
function makeWeather() {
  const N = 3500, pos = new Float32Array(N * 3), vel = new Float32Array(N * 3);
  for (let i = 0; i < N; i++) {
    pos[i * 3] = Math.random() * (W + 20) - 10; pos[i * 3 + 1] = Math.random() * 9; pos[i * 3 + 2] = Math.random() * (H + 20) - 10;
    vel[i * 3] = Math.random(); vel[i * 3 + 1] = Math.random(); vel[i * 3 + 2] = Math.random();
  }
  const geo = new THREE.BufferGeometry(); geo.setAttribute('position', new THREE.BufferAttribute(pos, 3));
  const mat = new THREE.PointsMaterial({ size: 0.12, transparent: true, opacity: 0, depthWrite: false, color: 0xffffff });
  const pts = new THREE.Points(geo, mat);
  scene.add(pts);
  return { pts, pos, vel, N, type: 'CLEAR', level: 0 };
}
function updateWeather(type, dt) {
  const fx = weatherFx;
  const target = type === 'CLEAR' || type === 'BIRDS' ? 0 : 1;
  fx.level += (target - fx.level) * Math.min(1, dt * 1.5);
  if (type !== 'CLEAR' && type !== 'BIRDS') fx.type = type;
  const m = fx.pts.material;
  const cfg = { SANDSTORM: { c: 0xb27a3a, s: 0.28, o: 0.8 }, SNOWFALL: { c: 0xffffff, s: 0.22, o: 0.95 },
    FOG: { c: 0xdfe5ea, s: 0.9, o: 0.12 }, GUST: { c: 0xe8f6ff, s: 0.12, o: 0.6 } }[fx.type] || { c: 0xffffff, s: 0.1, o: 0 };
  m.color.setHex(cfg.c); m.size = cfg.s; m.opacity = cfg.o * fx.level;
  fx.pts.visible = fx.level > 0.01;
  if (!fx.pts.visible) return;
  const p = fx.pos, v = fx.vel;
  for (let i = 0; i < fx.N; i++) {
    const j = i * 3;
    if (fx.type === 'SNOWFALL') { p[j] += Math.sin(t * 0.8 + i) * 0.004; p[j + 1] -= (0.6 + v[j + 1]) * dt; }
    else if (fx.type === 'FOG') { p[j] += 0.15 * dt; p[j + 1] = 0.3 + v[j + 1] * 2.5; }
    else if (fx.type === 'GUST') { p[j] += (14 + v[j] * 8) * dt; p[j + 1] -= 0.2 * dt; }
    else { p[j] += (7 + v[j] * 6) * dt; p[j + 1] -= (0.4 - v[j + 1] * 0.6) * dt; p[j + 2] += (v[j + 2] - 0.5) * 2 * dt; }
    if (p[j] > W + 10) p[j] = -10;
    if (p[j + 1] < 0) p[j + 1] = 9;
    if (p[j + 1] > 9) p[j + 1] = 0;
  }
  fx.pts.geometry.attributes.position.needsUpdate = true;
}
function makeBirds() {
  const group = new THREE.Group();
  const mat = new THREE.MeshStandardMaterial({ color: 0x2f2f2f, side: THREE.DoubleSide });
  for (let i = 0; i < 8; i++) {
    const shape = new THREE.Shape(); shape.moveTo(0, 0); shape.lineTo(-0.35, 0.12); shape.lineTo(-0.1, 0); shape.lineTo(-0.35, -0.12); shape.lineTo(0, 0);
    const b = new THREE.Mesh(new THREE.ShapeGeometry(shape), mat); b.rotation.x = -Math.PI / 2;
    const holder = new THREE.Group(); holder.add(b); holder.userData.phase = i * 0.8; group.add(holder);
  }
  group.visible = false; scene.add(group);
  return group;
}

/* ------------------------------------------------------------------ caméra */
function setCamera(kind, instant) {
  followName = '';
  document.getElementById('camFollow').value = '';
  const target = new THREE.Vector3(W / 2, envKey === 'MOUNTAIN' ? 2 : 0, H / 2);
  const pos = kind === 'top' ? new THREE.Vector3(W / 2, 32, H / 2 + 0.01) : new THREE.Vector3(W / 2 - 4, 17, H + 13);
  controls.target.copy(target);
  if (instant) camera.position.copy(pos); else camTween = { pos, t: 0, start: camera.position.clone() };
}
let camTween = null;
document.getElementById('camOverview').onclick = () => setCamera('overview');
document.getElementById('camTop').onclick = () => setCamera('top');
document.getElementById('camFollow').onchange = (e) => { followName = e.target.value; };

/* ------------------------------------------------------------------ sources de données */
const ui = (id) => document.getElementById(id);
let mode = 'live', replay = null, playhead = 0, playing = true, rSpeed = 2;
let liveState = null, lastTick = -1, lastTickTime = 0, tickDur = 150;
let prevFrame = null, curFrame = null;

const ENV_FR = { DESERT: 'Désert', COASTAL: 'Côtier', URBAN: 'Toit urbain', SNOW: 'Montagne enneigée',
  MOUNTAIN: 'Montagne en terrasses (Chine)', CSP: 'Centrale à tour (CSP)' };
async function detectSource() {
  const params = new URLSearchParams(location.search);
  if (window.REPLAY_DATA) return startReplay(window.REPLAY_DATA);
  // replays intégrés (fichier autonome) ou fichiers voisins (page publiée) : un par environnement
  const sources = window.REPLAYS || window.REPLAY_SOURCES;
  if (sources) {
    const keys = Object.keys(sources);
    const want = location.hash.slice(1).toUpperCase();
    const k = keys.includes(want) ? want : (keys.includes(window.DEFAULT_REPLAY) ? window.DEFAULT_REPLAY : keys[0]);
    const sel = document.createElement('select');
    sel.innerHTML = keys.map((x) => `<option value="${x}" ${x === k ? 'selected' : ''}>${ENV_FR[x] || x}</option>`).join('');
    sel.onchange = () => { location.hash = '#' + sel.value.toLowerCase(); location.reload(); };
    ui('replayCtl').prepend(sel);
    window.addEventListener('hashchange', () => location.reload());
    if (window.REPLAYS) return startReplay(window.REPLAYS[k]);
    ui('envLabel').textContent = 'Chargement du replay…';
    const r = await fetch(sources[k]);
    return startReplay(await r.json());
  }
  if (params.get('replay')) {
    const r = await fetch(params.get('replay'));
    return startReplay(await r.json());
  }
  try {
    const r = await fetch('./api/state', { cache: 'no-store' });
    if (!r.ok) throw new Error();
    const st = await r.json();
    startLive(st);
  } catch (e) {
    ui('loader').classList.remove('hidden');
  }
}
ui('replayFile').onchange = (e) => {
  const f = e.target.files[0]; if (!f) return;
  f.text().then((txt) => { ui('loader').classList.add('hidden'); startReplay(JSON.parse(txt)); });
};

function startLive(st) {
  mode = 'live';
  ui('modeLbl').textContent = 'EN DIRECT'; ui('modeLbl').className = 'chip live';
  ui('replayCtl').classList.add('hidden');
  buildScene(st.map);
  onLiveState(st);
  setInterval(async () => {
    try { const r = await fetch('./api/state', { cache: 'no-store' }); onLiveState(await r.json()); } catch (e) { /* simulation arrêtée */ }
  }, 120);
  ui('btnPause').onclick = () => fetch('./api/control?cmd=pause');
  ui('btnResume').onclick = () => fetch('./api/control?cmd=resume');
  ui('liveSpeed').onchange = (e) => fetch('./api/control?cmd=speed&value=' + e.target.value);
  ui('chatForm').onsubmit = (e) => {
    e.preventDefault();
    const q = ui('chatInput').value.trim(); if (!q) return;
    fetch('./api/ask?q=' + encodeURIComponent(q)); ui('chatInput').value = '';
  };
}
function onLiveState(st) {
  liveState = st;
  const snap = st.snapshot || {};
  const tk = snap.tick ?? -1;
  if (tk !== lastTick && snap.drones) {
    const now = performance.now();
    if (lastTick >= 0) tickDur = Math.max(60, Math.min(1500, 0.7 * tickDur + 0.3 * (now - lastTickTime)));
    lastTick = tk; lastTickTime = now;
    prevFrame = curFrame; curFrame = snapshotToFrame(snap);
    applyFrame(curFrame, true);
  }
  renderSidePanels(snap, (st.forecast || {}).events || [], st.logs || [], st.supervisor || [], st.chat || []);
}
function snapshotToFrame(s) {
  return { t: s.tick, w: s.weather, p: s.powerKw, ir: s.irradiance, sp: s.storagePct, k: s.kpis, dl: s.deadlocks,
    s: (s.strings || []).map((x) => x.dirt),
    d: (s.drones || []).map((x) => [x.name, x.pos[0], x.pos[1], x.state, x.battery, x.water, x.airborne, x.task, x.blockedBy]) };
}

function startReplay(data) {
  mode = 'replay'; replay = data;
  ui('modeLbl').textContent = 'REPLAY'; ui('modeLbl').className = 'chip replay';
  ui('liveCtl').classList.add('hidden'); ui('replayCtl').classList.remove('hidden');
  ui('chatTabBtn').classList.add('hidden');
  buildScene(data.map);
  const scrub = ui('scrub'); scrub.max = data.frames.length - 1;
  scrub.oninput = () => { playhead = +scrub.value; lastApplied = -1; };
  ui('btnPlay').onclick = () => { playing = !playing; ui('btnPlay').textContent = playing ? '⏸' : '▶'; };
  ui('rSpeed').onchange = (e) => { rSpeed = +e.target.value; };
  ui('kMsg').textContent = `Replay : ${data.meta.strategy} + superviseur ${data.meta.supervisor}, graine ${data.meta.seed}`;
}
let lastApplied = -1;
function replayStep(dt) {
  const n = replay.frames.length;
  if (playing) playhead = Math.min(n - 1, playhead + dt * 5 * rSpeed);
  const i = Math.floor(playhead);
  if (i !== lastApplied) {
    prevFrame = replay.frames[Math.max(0, i)]; curFrame = replay.frames[Math.min(n - 1, i + 1)];
    applyFrame(curFrame, false);
    ui('scrub').value = i;
    const t = curFrame.t;
    const logs = replay.events.filter((e) => e.t <= t).slice(-40).map((e) => e.text);
    const sup = replay.events.filter((e) => e.t <= t && e.text.includes('Décision')).slice(-12)
      .map((e) => ({ tick: e.t, text: e.text.replace(/^.*Décision : /, ''), trace: [] }));
    const fc = (replay.weather || []).filter((e) => e.start - t <= 40 && e.start + e.duration >= t);
    renderSidePanels({ tick: t, maxTicks: replay.meta.ticks, weather: curFrame.w, powerKw: curFrame.p, storagePct: curFrame.sp,
      kpis: curFrame.k, irradiance: curFrame.ir }, fc, logs, sup, []);
    lastApplied = i;
  }
  return playhead - i;
}

/* ------------------------------------------------------------------ application d'une image */
function applyFrame(f, live) {
  if (!MAP) return;
  // salissure des chaînes
  const dirty = new THREE.Color(style.dirty);
  MAP.strings.forEach((s, i) => {
    const d = f.s[i] ?? 0;
    const mat = stringMat[s.id];
    if (envKey === 'CSP') { mat.color.copy(new THREE.Color(0xe6eef5).lerp(dirty, Math.min(1, d * 1.1))); mat.roughness = 0.12 + 0.6 * d; mat.userData.clean = 1 - d; }
    else mat.color.copy(CLEAN_PANEL.clone().lerp(dirty, Math.min(1, d * 1.1)));
    if (beams[s.id]) beams[s.id].userData.clean = 1 - d;
  });
  for (const row of f.d) {
    const [name, x, y, state, battery, water, airborne, task, blockedBy] = row;
    const d = drones[name] || makeDrone(name);
    const p = cellCenter(x, y);
    if (live) { d.from.copy(d.cur.lengthSq() ? d.cur : p); d.to.copy(p); }
    d.state = state; d.battery = battery; d.water = water; d.airborne = airborne; d.task = task; d.blockedBy = blockedBy;
    const key = state + Math.round(battery) + '|' + Math.round(water);
    if (key !== d.key) { d.key = key; drawLabel(d); }
  }
}

/* ------------------------------------------------------------------ panneaux HTML */
function renderSidePanels(s, events, logs, sup, chat) {
  const k = s.kpis || {};
  const max = s.maxTicks || 900;
  ui('tickBar').style.width = (100 * (s.tick || 0) / max) + '%';
  ui('tickLbl').textContent = `t = ${s.tick ?? 0} / ${max}`;
  const minutes = (s.tick || 0) + 6 * 60; // 1 tick = 1 minute, début à 6 h
  ui('clockLbl').textContent = `heure simulée ${String(Math.floor(minutes / 60) % 24).padStart(2, '0')}:${String(minutes % 60).padStart(2, '0')}`;
  const w = s.weather || 'CLEAR';
  ui('weatherChip').textContent = WEATHER_FR[w] || w;
  ui('weatherChip').className = 'chip' + (HAZARD.has(w) ? ' hazard' : '');
  ui('forecastLbl').textContent = events.length
    ? 'Prévisions : ' + events.map((e) => `${WEATHER_FR[e.type] || e.type} à t=${e.start}`).join(' · ') : 'Prévisions : rien d\'annoncé';
  ui('kPower').textContent = (s.powerKw ?? 0).toFixed(1) + ' kW';
  ui('kEnergy').textContent = Math.round(100 * (k.energy_ratio || 0)) + ' %';
  ui('kEff').textContent = Math.round(100 * (k.avg_efficiency || 0)) + ' %';
  ui('kClean').textContent = `${k.cleanings ?? 0}`;
  ui('kDead').textContent = `${k.deadlocks ?? 0}`;
  ui('kFail').textContent = `${k.battery_failures ?? 0}`;
  if (mode === 'live') ui('kMsg').textContent = `${k.acl_messages ?? 0} messages FIPA-ACL échangés`;
  if (s.storagePct >= 0) { ui('storageBox').classList.remove('hidden'); ui('storageBar').style.width = s.storagePct + '%'; }

  // flotte
  const list = ui('droneList');
  list.innerHTML = Object.values(drones).map((d) => `
    <div class="drone" data-name="${d.name}">
      <div class="name"><span class="dot" style="background:${STATE_COLOR[d.state]}"></span>${d.name.replace('drone', 'D')}</div>
      <div><div class="small">${STATE_FR[d.state] || d.state}${d.task ? ' · ' + d.task : ''}${d.blockedBy ? ' · <span style="color:#ff8a80">bloqué</span>' : ''}</div>
        <div class="bars"><div class="bar"><div style="width:${Math.min(100, d.battery / 1.5)}%;background:${d.battery < 37 ? '#ff5e57' : '#2ecc71'}"></div></div>
        <div class="bar"><div style="width:${Math.min(100, d.water / 0.24)}%;background:#4fc3f7"></div></div></div></div>
    </div>`).join('');
  list.querySelectorAll('.drone').forEach((el) => { el.onclick = () => { followName = el.dataset.name; ui('camFollow').value = followName; }; });

  ui('tab-log').innerHTML = logs.slice().reverse().map((l) => `<div>${esc(l)}</div>`).join('');
  ui('tab-sup').innerHTML = sup.length ? sup.slice().reverse().map((x) => `<div class="sup-item"><b>t=${x.tick}</b> ${esc(x.text)}
      ${(x.trace || []).map((tr) => `<div class="trace">↳ ${esc(tr)}</div>`).join('')}</div>`).join('')
    : '<div class="muted">Le superviseur n\'a encore rien décidé.</div>';
  if (chat.length) ui('chatList').innerHTML = chat.map((m) => `<div class="msg"><b>${esc(m.who)} :</b> ${md(m.text)}</div>`).join('');
}
const esc = (s) => String(s).replace(/[&<>]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;' }[c]));
document.querySelectorAll('.tab').forEach((b) => b.onclick = () => {
  document.querySelectorAll('.tab').forEach((x) => x.classList.remove('active'));
  b.classList.add('active');
  ['sup', 'log', 'chat'].forEach((n) => ui('tab-' + n).classList.toggle('hidden', n !== b.dataset.tab));
});
ui('legend').innerHTML = Object.entries(STATE_FR).map(([k, v]) => `<span><span class="dot" style="background:${STATE_COLOR[k]}"></span> ${v}</span>`).join('');

/* ------------------------------------------------------------------ boucle d'animation */
const clock = new THREE.Clock();
let t = 0;
function animate() {
  requestAnimationFrame(animate);
  const dt = Math.min(0.05, clock.getDelta());
  t += dt;
  if (!MAP) { renderer.render(scene, camera); return; }
  let alpha = 1;
  if (mode === 'replay' && replay) alpha = replayStep(dt);
  else alpha = Math.min(1, (performance.now() - lastTickTime) / tickDur);
  const frame = curFrame || {};
  const irr = frame.ir ?? 0.8;
  const weather = frame.w || 'CLEAR';

  // soleil et ciel (cycle jour)
  const phase = ((frame.t || 0) / 600) * Math.PI * 2;
  const elev = Math.max(0.08, (irr - 0.1) / 0.9);
  const sunDir = new THREE.Vector3(Math.cos(phase) * 0.9, 0.25 + elev, 0.6).normalize();
  sun.position.copy(new THREE.Vector3(W / 2, 0, H / 2).addScaledVector(sunDir, 50));
  sun.target.position.set(W / 2, 0, H / 2);
  const storm = HAZARD.has(weather) ? 1 : 0;
  sun.intensity = 0.4 + 2.2 * elev * (1 - 0.6 * storm);
  hemi.intensity = 0.45 + 0.6 * elev;
  const sky = new THREE.Color(0x1c2b45).lerp(new THREE.Color(style.sky), elev);
  if (elev < 0.35) sky.lerp(new THREE.Color(0xf2a65a), (0.35 - elev) * 1.2);
  if (weather === 'SANDSTORM') sky.lerp(new THREE.Color(0xc89a5a), 0.75);
  if (weather === 'SNOWFALL' || weather === 'FOG') sky.lerp(new THREE.Color(0xd5dde4), 0.7);
  scene.background = sky;
  scene.fog.color.copy(sky);
  const fogTarget = weather === 'FOG' ? 0.07 : weather === 'SANDSTORM' ? 0.05 : weather === 'SNOWFALL' ? 0.035 : 0.006;
  scene.fog.density += (fogTarget - scene.fog.density) * Math.min(1, dt * 1.5);

  // CSP : héliostats orientés entre soleil et tour, faisceaux, récepteur, cuve
  if (tower) {
    for (const h of heliostats) {
      const toTower = tower.pos.clone().sub(h.pos).normalize();
      const n = sunDir.clone().add(toTower).normalize();
      h.pivot.quaternion.slerp(new THREE.Quaternion().setFromUnitVectors(new THREE.Vector3(0, 1, 0), n), Math.min(1, dt * 3));
    }
    for (const id in beams) {
      const b = beams[id];
      b.material.opacity = Math.max(0, irr * (b.userData.clean ?? 1) * (1 - 0.8 * storm) * 0.55 + 0.03 * Math.sin(t * 8 + id.length));
    }
    for (const id in stringMat) {
      const m = stringMat[id];
      m.emissiveIntensity = 0.05 + 0.45 * irr * (m.userData.clean ?? 1) * (1 - 0.7 * storm);
    }
    const glow = 2 + 4 * irr * (1 - 0.7 * storm);
    receiverGlow.scale.set(glow, glow, 1);
    tower.receiver.material.emissiveIntensity = 0.4 + 1.4 * irr;
    const sp = Math.max(0.02, (frame.sp ?? 30) / 100);
    storageFill.scale.y = sp * 2.8;
    storageFill.position.y = sp * 1.4;
  }

  // drones
  for (const d of Object.values(drones)) {
    if (mode === 'replay' && prevFrame && curFrame) {
      const a = prevFrame.d.find((r) => r[0] === d.name), b = curFrame.d.find((r) => r[0] === d.name);
      if (a && b) { d.from.copy(cellCenter(a[1], a[2])); d.to.copy(cellCenter(b[1], b[2])); }
    }
    const e = alpha * alpha * (3 - 2 * alpha);
    d.cur.lerpVectors(d.from, d.to, e);
    const crashed = d.state === 'CRASHED';
    const targetAlt = crashed ? 0.12 : d.airborne ? 1.35 + 0.06 * Math.sin(t * 3 + d.name.length) : 0.2;
    d.alt += (targetAlt - d.alt) * Math.min(1, dt * 3);
    d.root.position.set(d.cur.x, d.cur.y + d.alt, d.cur.z);
    const mv = d.to.clone().sub(d.from);
    if (mv.lengthSq() > 0.01) {
      const yaw = Math.atan2(mv.x, mv.z);
      d.yaw += Math.atan2(Math.sin(yaw - d.yaw), Math.cos(yaw - d.yaw)) * Math.min(1, dt * 6);
    }
    d.root.rotation.set(crashed ? 0.5 : mv.z * 0.15 * (1 - e), d.yaw, crashed ? 0.3 : -mv.x * 0.15 * (1 - e));
    const spin = d.airborne && !crashed ? 40 : d.state === 'DOCKED' ? 0 : 3;
    d.rotors.forEach((r, i) => { r.rotation.y += spin * dt * (i % 2 ? 1 : -1); });
    d.led.material.emissive.set(STATE_COLOR[d.state] || '#ffffff');
    d.led.material.color.set(STATE_COLOR[d.state] || '#ffffff');
    d.sprite.position.set(d.cur.x, d.cur.y + d.alt + 0.75, d.cur.z);
    d.alert.position.set(d.cur.x, d.cur.y + 0.08, d.cur.z);
    d.alert.material.opacity = d.blockedBy ? 0.5 + 0.4 * Math.sin(t * 10) : 0;
    // jet d'eau vers les panneaux (situés au sud de la case de service)
    d.spray.visible = d.state === 'CLEANING';
    if (d.spray.visible) {
      const arr = d.spray.geometry.attributes.position.array;
      for (let i = 0; i < d.seeds.length; i++) {
        const u = (d.seeds[i] + t * 1.6) % 1;
        const sx = (Math.sin(i * 12.9) * 0.5) * u;
        arr[i * 3] = d.root.position.x + sx;
        arr[i * 3 + 1] = d.root.position.y - 0.15 - u * 0.9;
        arr[i * 3 + 2] = d.root.position.z + 0.2 + u * 1.3;
      }
      d.spray.geometry.attributes.position.needsUpdate = true;
    }
  }

  // oiseaux (environnement urbain) autour des chaînes touchées
  const ft = frame.t || 0;
  const evs = mode === 'replay' ? (replay.weather || []) : ((liveState && liveState.forecast && liveState.forecast.events) || []);
  const bird = evs.find((e) => e.type === 'BIRDS' && ft >= e.start && ft <= e.start + 18);
  birds.visible = !!bird;
  if (bird) {
    const c = stringCenter[(bird.targets || [])[0]] || new THREE.Vector3(W / 2, 0, H / 2);
    birds.children.forEach((b, i) => {
      const a = t * 1.4 + b.userData.phase;
      b.position.set(c.x + Math.cos(a) * (1.5 + i * 0.15), 2.2 + Math.sin(a * 2) * 0.3, c.z + Math.sin(a) * (1.5 + i * 0.15));
      b.rotation.y = -a; b.children[0].scale.y = 0.6 + 0.4 * Math.abs(Math.sin(t * 12 + i));
    });
  }

  updateWeather(weather, dt);
  scene.children.forEach((o) => { if (o.userData.sea) o.position.y = 0.01 + Math.sin(t) * 0.03; });

  // caméra : transition, suivi d'un drone
  if (camTween) {
    camTween.t = Math.min(1, camTween.t + dt * 1.5);
    camera.position.lerpVectors(camTween.start, camTween.pos, camTween.t * camTween.t * (3 - 2 * camTween.t));
    if (camTween.t >= 1) camTween = null;
  }
  if (followName && drones[followName]) {
    const p = drones[followName].root.position;
    controls.target.lerp(p, Math.min(1, dt * 4));
    const desired = p.clone().add(new THREE.Vector3(-3, 3.2, 4.5));
    camera.position.lerp(desired, Math.min(1, dt * 2));
  }
  controls.update();
  renderer.render(scene, camera);
}

function mulberry32(a) { return function () { a |= 0; a = a + 0x6D2B79F5 | 0; let t = Math.imul(a ^ a >>> 15, 1 | a); t = t + Math.imul(t ^ t >>> 7, 61 | t) ^ t; return ((t ^ t >>> 14) >>> 0) / 4294967296; }; }

animate();
detectSource();
window.__solarclean = { scene, camera, drones, setCamera };

/* Mini-rendu Markdown pour les réponses du LLM (gras, listes, tableaux), après échappement HTML. */
function md(text) {
  let t = esc(text || '');
  // tableau sur une seule ligne "| a | b | | --- | --- | | c | d |" -> lignes séparées
  if (/\|\s*-{3,}/.test(t) && !t.includes('\n')) {
    const a = t.indexOf('|'), b = t.lastIndexOf('|');
    t = t.slice(0, a) + '\n' + t.slice(a, b + 1).replace(/\|\s+\|/g, '|\n|') + '\n' + t.slice(b + 1);
  }
  const lines = t.split('\n');
  const out = []; let table = null;
  const flush = () => { if (table) { out.push('<table class="mdt">' + table.join('') + '</table>'); table = null; } };
  for (const raw of lines) {
    const l = raw.trim();
    if (/^\|.*\|$/.test(l)) {
      if (/^\|[\s:|-]+\|$/.test(l)) continue;           // ligne de séparation
      const cells = l.slice(1, -1).split('|').map((c) => c.trim());
      if (!table) { table = []; table.push('<tr>' + cells.map((c) => `<th>${c}</th>`).join('') + '</tr>'); }
      else table.push('<tr>' + cells.map((c) => `<td>${c}</td>`).join('') + '</tr>');
      continue;
    }
    flush();
    if (/^[-*•]\s+/.test(l)) out.push('<div class="mdli">• ' + l.replace(/^[-*•]\s+/, '') + '</div>');
    else if (l) out.push('<div>' + l + '</div>');
  }
  flush();
  return out.join('').replace(/\*\*(.+?)\*\*/g, '<b>$1</b>').replace(/`([^`]+)`/g, '<code>$1</code>');
}
