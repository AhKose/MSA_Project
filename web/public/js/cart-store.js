// Browser cart. Persists ONLY product IDs (SKUs) and quantities in localStorage, so the cart survives
// page navigation and refresh in the same browser. Names, images and stock are always re-read from Inventory.
// Stored format under KEY:  [{"sku":"KB-001","quantity":2}, ...]

const KEY = 'msa-demo.cart';
export const MAX_QUANTITY = 1000; // same limits as the Orders API
export const MAX_LINES = 20;
const SKU = /^[A-Za-z0-9._-]{1,64}$/;
const listeners = new Set();

function sanitize(raw) {
  if (!Array.isArray(raw)) return [];
  const seen = new Set();
  const items = [];
  for (const entry of raw) {
    const sku = entry && typeof entry.sku === 'string' ? entry.sku : null;
    const quantity = entry ? Number(entry.quantity) : NaN;
    if (!sku || !SKU.test(sku) || seen.has(sku) || !Number.isInteger(quantity) || quantity < 1) continue;
    seen.add(sku);
    items.push({ sku, quantity: Math.min(quantity, MAX_QUANTITY) });
  }
  return items.slice(0, MAX_LINES);
}

export function getItems() {
  try {
    return sanitize(JSON.parse(localStorage.getItem(KEY) || '[]'));
  } catch {
    return [];
  }
}

function save(items) {
  const clean = sanitize(items).map(({ sku, quantity }) => ({ sku, quantity }));
  if (clean.length === 0) localStorage.removeItem(KEY);
  else localStorage.setItem(KEY, JSON.stringify(clean));
  listeners.forEach((fn) => fn(clean));
  return clean;
}

export function count() {
  return getItems().reduce((sum, i) => sum + i.quantity, 0);
}

export function quantityOf(sku) {
  return getItems().find((i) => i.sku === sku)?.quantity ?? 0;
}

/** Adds to an existing line or appends a new one. Returns false if the cart already has MAX_LINES products. */
export function add(sku, quantity) {
  const items = getItems();
  const line = items.find((i) => i.sku === sku);
  if (line) line.quantity = Math.min(line.quantity + quantity, MAX_QUANTITY);
  else if (items.length >= MAX_LINES) return false;
  else items.push({ sku, quantity });
  save(items);
  return true;
}

export function setQuantity(sku, quantity) {
  const items = getItems();
  const line = items.find((i) => i.sku === sku);
  if (!line) return;
  line.quantity = Math.max(1, Math.min(quantity, MAX_QUANTITY));
  save(items);
}

export function remove(sku) {
  save(getItems().filter((i) => i.sku !== sku));
}

export function clear() {
  save([]);
}

/** Called with the new item list whenever the cart changes, in this tab or another tab. */
export function subscribe(fn) {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

window.addEventListener('storage', (e) => {
  if (e.key === KEY || e.key === null) {
    const items = getItems();
    listeners.forEach((fn) => fn(items));
  }
});
