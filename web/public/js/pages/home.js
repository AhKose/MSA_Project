// Storefront landing page: product cards with live availability from Inventory.
import { api } from '../api.js';
import * as cart from '../cart-store.js';
import { renderLayout } from '../layout.js';
import { h, showOnly, availabilityBadge, productImage, toast, setTitle } from '../ui.js';

const REFRESH_MS = 15000;

renderLayout('shop');
setTitle('');

const loading = document.querySelector('[data-testid="catalog-loading"]');
const grid = document.querySelector('[data-testid="product-grid"]');
const empty = document.querySelector('[data-testid="catalog-empty"]');
const error = document.querySelector('[data-testid="catalog-error"]');
const updated = document.querySelector('[data-testid="catalog-updated"]');
let loadedOnce = false;

function card(p) {
  const href = `/products/${encodeURIComponent(p.sku)}`;
  const add = h('button', {
    type: 'button', class: 'btn btn-secondary', dataset: { testid: `add-${p.sku}` },
    disabled: p.available <= 0, 'aria-label': `Add one ${p.name} to cart`,
    onclick: () => {
      if (!cart.add(p.sku, 1)) {
        toast(`Your cart already holds ${cart.MAX_LINES} different products.`);
        return;
      }
      toast(`Added 1 × ${p.name} to your cart.`, h('a', { href: '/cart' }, 'View cart'));
    },
  }, p.available <= 0 ? 'Sold out' : 'Add to cart');

  return h('article', { class: 'card product-card', dataset: { testid: `product-card-${p.sku}` } },
    h('a', { href, class: 'thumb', tabindex: '-1', 'aria-hidden': 'true' }, productImage(p)),
    h('div', { class: 'body' },
      h('h3', {}, h('a', { href, dataset: { testid: `product-link-${p.sku}` } }, p.name)),
      h('p', { class: 'desc' }, p.description),
      h('div', { class: 'actions' }, availabilityBadge(p, `availability-${p.sku}`), add)));
}

async function load() {
  const res = await api.listProducts();
  if (!res.ok) {
    // Keep showing the last good catalog on a failed background refresh.
    if (!loadedOnce) {
      document.querySelector('[data-testid="catalog-error-detail"]').textContent =
        res.status ? `The Inventory service answered with HTTP ${res.status}.` : res.body.detail;
      showOnly(error, loading, grid, empty, error);
    }
    return;
  }
  loadedOnce = true;
  if (res.body.length === 0) {
    showOnly(empty, loading, grid, empty, error);
    return;
  }
  grid.replaceChildren(...res.body.map(card));
  showOnly(grid, loading, grid, empty, error);
  updated.textContent = `Availability updated ${new Date().toLocaleTimeString()}`;
}

document.querySelector('[data-testid="catalog-retry"]').addEventListener('click', () => {
  showOnly(loading, loading, grid, empty, error);
  load();
});

load();
setInterval(() => { if (document.visibilityState === 'visible') load(); }, REFRESH_MS);
document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') load(); });
