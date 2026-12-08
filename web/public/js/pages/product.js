// Product detail page: /products/{sku}
import { api } from '../api.js';
import * as cart from '../cart-store.js';
import { renderLayout } from '../layout.js';
import { h, showOnly, availabilityBadge, toast, setTitle } from '../ui.js';

renderLayout('shop');

const sku = decodeURIComponent(location.pathname.split('/')[2] || '');
const $ = (id) => document.querySelector(`[data-testid="${id}"]`);
const loading = $('product-loading');
const detail = $('product-detail');
const notFound = $('product-not-found');
const error = $('product-error');
const qtyInput = $('qty-input');
const dec = $('qty-decrease');
const inc = $('qty-increase');
const addButton = $('add-to-cart');
let product = null;

function maxSelectable() {
  // The selector is capped at current availability; Inventory still decides at checkout.
  return Math.max(0, Math.min(product.available, cart.MAX_QUANTITY));
}

function readQty() {
  const n = Number.parseInt(qtyInput.value, 10);
  return Number.isInteger(n) ? n : 1;
}

function setQty(n) {
  const max = maxSelectable();
  const value = max === 0 ? 0 : Math.max(1, Math.min(n, max));
  qtyInput.value = String(value);
  dec.disabled = value <= 1;
  inc.disabled = value >= max;
}

function renderInCartNote() {
  const n = cart.quantityOf(sku);
  $('in-cart-note').replaceChildren(...(n > 0
    ? [`You have ${n} in your cart. `, h('a', { href: '/cart', dataset: { testid: 'view-cart' } }, 'View cart')]
    : []));
}

function render(p) {
  product = p;
  setTitle(p.name);
  $('breadcrumb-current').textContent = p.name;
  const img = $('product-image');
  img.src = p.imageUrl || '/images/placeholder.svg';
  img.alt = p.imageAlt || p.name;
  $('product-sku').textContent = p.sku;
  $('product-name').textContent = p.name;
  $('product-description').textContent = p.description || '';
  $('product-availability-wrap').replaceChildren(availabilityBadge(p, 'product-availability'));
  qtyInput.max = String(maxSelectable());
  qtyInput.disabled = p.available <= 0;
  addButton.disabled = p.available <= 0;
  addButton.textContent = p.available <= 0 ? 'Out of stock' : 'Add to cart';
  setQty(readQty());
  renderInCartNote();
  showOnly(detail, loading, detail, notFound, error);
}

async function load() {
  if (!sku) {
    showOnly(notFound, loading, detail, notFound, error);
    return;
  }
  const res = await api.getProduct(sku);
  if (res.status === 404) {
    setTitle('Product not found');
    showOnly(notFound, loading, detail, notFound, error);
  } else if (!res.ok) {
    showOnly(error, loading, detail, notFound, error);
  } else {
    render(res.body);
  }
}

dec.addEventListener('click', () => setQty(readQty() - 1));
inc.addEventListener('click', () => setQty(readQty() + 1));
qtyInput.addEventListener('change', () => setQty(readQty()));

$('buy-form').addEventListener('submit', (e) => {
  e.preventDefault();
  if (!product || product.available <= 0) return;
  setQty(readQty());
  const quantity = readQty();
  if (!cart.add(product.sku, quantity)) {
    toast(`Your cart already holds ${cart.MAX_LINES} different products.`);
    return;
  }
  toast(`Added ${quantity} × ${product.name} to your cart.`, h('a', { href: '/cart' }, 'View cart'));
  renderInCartNote();
});

$('product-retry').addEventListener('click', () => {
  showOnly(loading, loading, detail, notFound, error);
  load();
});
cart.subscribe(renderInCartNote);
load();
