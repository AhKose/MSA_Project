// Small DOM helpers shared by all pages.

/** h('a', { href: '/', class: 'x', dataset: { testid: 'y' } }, 'text', childNode) */
export function h(tag, attrs = {}, ...children) {
  const el = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs || {})) {
    if (value === undefined || value === null || value === false) continue;
    if (key === 'class') el.className = value;
    else if (key === 'dataset') Object.assign(el.dataset, value);
    else if (key.startsWith('on') && typeof value === 'function') el.addEventListener(key.slice(2), value);
    else if (key === 'text') el.textContent = value;
    else el.setAttribute(key, value === true ? '' : value);
  }
  for (const child of children.flat()) {
    if (child === null || child === undefined || child === false) continue;
    el.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
  return el;
}

/** Shows exactly one element of a set of state elements (loading / content / empty / error...). */
export function showOnly(active, ...all) {
  for (const el of all) if (el) el.hidden = el !== active;
}

/** Stock is informational: Inventory decides at checkout. */
export function availability(product) {
  const n = product.available;
  if (n <= 0) return { text: 'Out of stock', tone: 'err' };
  if (n <= 5) return { text: `Only ${n} left`, tone: 'warn' };
  return { text: `${n} in stock`, tone: 'ok' };
}

export function availabilityBadge(product, testid) {
  const a = availability(product);
  return h('span', { class: `badge badge-${a.tone}`, dataset: { testid } }, a.text);
}

export function productImage(product, className) {
  return h('img', {
    src: product.imageUrl || '/images/placeholder.svg',
    alt: product.imageAlt || product.name,
    class: className,
    loading: 'lazy',
    width: 480,
    height: 360,
  });
}

export function formatDateTime(iso) {
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'medium' });
}

let toastTimer;
export function toast(...content) {
  document.querySelector('.toast')?.remove();
  const el = h('div', { class: 'toast', role: 'status', dataset: { testid: 'toast' } }, ...content);
  document.body.append(el);
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.remove(), 5000);
}

export const STORE_NAME = 'Studio Desk Supply';

export function setTitle(text) {
  document.title = text ? `${text} · ${STORE_NAME}` : `${STORE_NAME} · research demo`;
}
