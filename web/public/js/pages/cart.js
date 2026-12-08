// Cart page: /cart. The cart (SKUs + quantities) lives in the browser; product data comes from Inventory.
import { api } from '../api.js';
import * as cart from '../cart-store.js';
import { renderLayout } from '../layout.js';
import { h, showOnly, availability, productImage, setTitle } from '../ui.js';

renderLayout('cart');
setTitle('Cart');

const $ = (id) => document.querySelector(`[data-testid="${id}"]`);
const loading = $('cart-loading');
const empty = $('cart-empty');
const content = $('cart-content');
const errorBox = $('cart-error');
let products = new Map(); // sku -> product
let productsLoaded = false;

function line(item) {
  const p = products.get(item.sku);
  const notes = [];
  let problem = false;

  if (!productsLoaded) {
    // Inventory unreachable: keep the line editable without claiming anything about it.
  } else if (!p) {
    problem = true;
    notes.push(h('p', { class: 'note badge badge-err', dataset: { testid: `cart-note-${item.sku}` } },
      'This product is no longer in the catalog. Remove it to check out.'));
  } else if (item.quantity > p.available) {
    problem = true;
    const fixTo = p.available;
    notes.push(h('p', { class: 'note', dataset: { testid: `cart-note-${item.sku}` } },
      h('span', { class: 'badge badge-warn' },
        p.available === 0 ? 'Out of stock right now' : `Only ${p.available} available right now`),
      ' ',
      fixTo > 0
        ? h('button', { type: 'button', class: 'btn-link', dataset: { testid: `cart-fix-${item.sku}` },
            onclick: () => cart.setQuantity(item.sku, fixTo) }, `Change to ${fixTo}`)
        : null));
  } else {
    const a = availability(p);
    notes.push(h('p', { class: 'note muted', dataset: { testid: `cart-note-${item.sku}` } }, a.text));
  }

  const name = p ? p.name : item.sku;
  const qty = h('input', {
    type: 'number', min: '1', max: String(cart.MAX_QUANTITY), value: String(item.quantity), inputmode: 'numeric',
    'aria-label': `Quantity of ${name}`, dataset: { testid: `cart-qty-${item.sku}` },
    onchange: (e) => {
      const n = Number.parseInt(e.target.value, 10);
      if (Number.isInteger(n) && n >= 1) cart.setQuantity(item.sku, n);
      else e.target.value = String(item.quantity);
    },
  });

  return h('div', { class: `cart-line${problem ? ' has-problem' : ''}`, dataset: { testid: `cart-line-${item.sku}` } },
    p ? h('a', { href: `/products/${encodeURIComponent(p.sku)}`, tabindex: '-1' }, productImage(p))
      : h('img', { src: '/images/placeholder.svg', alt: '' }),
    h('div', {},
      h('h3', {}, p ? h('a', { href: `/products/${encodeURIComponent(p.sku)}` }, name) : name),
      h('span', { class: 'muted mono' }, item.sku),
      ...notes),
    h('div', { class: 'controls' },
      h('div', { class: 'qty' },
        h('button', { type: 'button', 'aria-label': `Decrease ${name}`, dataset: { testid: `cart-dec-${item.sku}` },
          disabled: item.quantity <= 1, onclick: () => cart.setQuantity(item.sku, item.quantity - 1) }, '−'),
        qty,
        h('button', { type: 'button', 'aria-label': `Increase ${name}`, dataset: { testid: `cart-inc-${item.sku}` },
          disabled: item.quantity >= cart.MAX_QUANTITY, onclick: () => cart.setQuantity(item.sku, item.quantity + 1) }, '+')),
      h('button', { type: 'button', class: 'btn-link', dataset: { testid: `cart-remove-${item.sku}` },
        onclick: () => cart.remove(item.sku) }, 'Remove')));
}

function render() {
  const items = cart.getItems();
  if (items.length === 0) {
    showOnly(empty, loading, empty, content);
    return;
  }
  $('cart-lines').replaceChildren(...items.map(line));
  $('cart-total-lines').textContent = String(items.length);
  $('cart-total-units').textContent = String(items.reduce((s, i) => s + i.quantity, 0));
  const blocked = productsLoaded && items.some((i) => !products.has(i.sku));
  const checkout = $('go-to-checkout');
  checkout.toggleAttribute('aria-disabled', blocked);
  checkout.classList.toggle('disabled', blocked);
  checkout.onclick = blocked ? (e) => e.preventDefault() : null;
  showOnly(content, loading, empty, content);
}

async function load() {
  if (cart.getItems().length === 0) {
    render();
    return;
  }
  const res = await api.listProducts();
  if (!res.ok) {
    errorBox.replaceChildren(h('strong', {}, 'Product details could not be loaded.'),
      'Your cart is kept. Names and availability will appear when the Inventory service answers again.');
    errorBox.hidden = false;
  } else {
    errorBox.hidden = true;
    products = new Map(res.body.map((p) => [p.sku, p]));
    productsLoaded = true;
  }
  render();
}

cart.subscribe(render);
load();
