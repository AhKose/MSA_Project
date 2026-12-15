// Checkout page: /checkout. Contact and delivery details go to Orders (POST /api/checkout), which validates them,
// reserves stock through Inventory and confirms or rejects the order. Details are never stored in the browser.
import { api } from '../api.js';
import * as cart from '../cart-store.js';
import { renderLayout } from '../layout.js';
import { h, showOnly, productImage, setTitle } from '../ui.js';

renderLayout('cart');
setTitle('Checkout');

const $ = (id) => document.querySelector(`[data-testid="${id}"]`);
const loading = $('checkout-loading');
const empty = $('checkout-empty');
const content = $('checkout-content');
const form = $('checkout-form');
const banner = $('checkout-error');
const submit = $('place-order');
let products = new Map();

function renderSummary() {
  const items = cart.getItems();
  if (items.length === 0) {
    showOnly(empty, loading, empty, content);
    return;
  }
  $('checkout-summary').replaceChildren(...items.map((i) => {
    const p = products.get(i.sku);
    return h('li', { dataset: { testid: `checkout-line-${i.sku}` } },
      p ? productImage(p) : h('img', { src: '/images/placeholder.svg', alt: '' }),
      h('span', {}, p ? p.name : i.sku),
      h('span', { class: 'mono' }, `× ${i.quantity}`));
  }));
  $('checkout-total-units').textContent = String(items.reduce((s, i) => s + i.quantity, 0));
  showOnly(content, loading, empty, content);
}

async function loadProducts() {
  const res = await api.listProducts();
  if (res.ok) products = new Map(res.body.map((p) => [p.sku, p]));
}

function value(name) {
  return form.elements.namedItem(name).value;
}

function clearErrors() {
  banner.hidden = true;
  banner.replaceChildren();
  form.querySelectorAll('.field').forEach((f) => {
    f.classList.remove('invalid');
    f.querySelector('.error')?.remove();
    f.querySelector('input').removeAttribute('aria-invalid');
    f.querySelector('input').removeAttribute('aria-describedby');
  });
}

function showBanner(title, ...body) {
  banner.replaceChildren(h('strong', { dataset: { testid: 'checkout-error-title' } }, title), ...body);
  banner.hidden = false;
  banner.focus();
}

function nameOf(sku) {
  return products.get(sku)?.name ?? sku;
}

function showFieldErrors(problem) {
  const fieldErrors = problem.fieldErrors || [];
  const other = [];
  let first = null;
  for (const fe of fieldErrors) {
    const field = form.querySelector(`.field[data-field="${CSS.escape(fe.field)}"]`);
    if (!field) {
      other.push(fe);
      continue;
    }
    if (field.classList.contains('invalid')) continue; // one message per field is enough
    const input = field.querySelector('input');
    const id = `${input.id}-error`;
    field.classList.add('invalid');
    input.setAttribute('aria-invalid', 'true');
    input.setAttribute('aria-describedby', id);
    field.append(h('p', { class: 'error', id, dataset: { testid: `error-${input.name}` } }, fe.message));
    first ??= input;
  }
  showBanner('Please check your details.',
    'The Orders service could not accept the form. Correct the highlighted fields and place the order again.',
    other.length ? h('ul', {}, other.map((fe) => h('li', {}, `${fe.field}: ${fe.message}`))) : null);
  first?.focus();
}

function showStockProblem(problem) {
  const lines = (problem.shortages || []).map((s) => h('li', { dataset: { testid: `checkout-shortage-${s.sku}` } },
    `${nameOf(s.sku)}: you asked for ${s.requested}, `,
    s.available === 0 ? 'it is now out of stock.' : `only ${s.available} ${s.available === 1 ? 'is' : 'are'} available now.`));
  showBanner('Some items are no longer available in the quantity you chose.',
    'Stock changed after these items were added to your cart. Nothing was reserved or charged, and your cart is unchanged so you can adjust it.',
    h('ul', { dataset: { testid: 'checkout-shortages' } }, lines),
    h('a', { class: 'btn btn-secondary', href: '/cart', dataset: { testid: 'back-to-cart' } }, 'Review cart'),
    problem.orderId ? h('p', { class: 'muted', style: 'font-size:.85rem;margin:10px 0 0' },
      'Reference of the rejected attempt: ', h('span', { class: 'mono', dataset: { testid: 'checkout-rejected-order-id' } }, problem.orderId)) : null);
}

form.addEventListener('submit', async (e) => {
  e.preventDefault();
  const items = cart.getItems();
  if (items.length === 0) {
    renderSummary();
    return;
  }
  clearErrors();
  submit.disabled = true;
  submit.textContent = 'Placing order…';
  try {
    const res = await api.checkout({
      items,
      customer: { name: value('name'), email: value('email') },
      deliveryAddress: {
        line1: value('line1'), line2: value('line2'), city: value('city'),
        postalCode: value('postalCode'), country: value('country'),
      },
      deliveryOption: value('deliveryOption'), // the checked radio: STANDARD (default) or EXPRESS
    });
    if (res.status === 201) {
      cart.clear();
      sessionStorage.setItem('msa-demo.just-placed', res.body.orderId); // only the ID, to greet on the next page
      location.assign(`/orders/${encodeURIComponent(res.body.orderId)}`);
      return;
    }
    const problem = res.body || {};
    if (res.status === 400) {
      showFieldErrors(problem);
    } else if (res.status === 409) {
      await loadProducts();
      renderSummary();
      showStockProblem(problem);
    } else if (res.status === 422) {
      showBanner('Some products are no longer sold.',
        'Remove these products from your cart and try again. Nothing was reserved.',
        h('ul', {}, (problem.unknownSkus || []).map((s) => h('li', {}, nameOf(s)))),
        h('a', { class: 'btn btn-secondary', href: '/cart', dataset: { testid: 'back-to-cart' } }, 'Review cart'));
    } else {
      showBanner(problem.title || 'The order could not be placed.',
        res.status === 503
          ? 'Stock could not be checked right now. Your cart is unchanged; please try again in a moment.'
          : (problem.detail || `Unexpected answer (HTTP ${res.status}). Your cart is unchanged; please try again.`));
    }
  } finally {
    submit.disabled = false;
    submit.textContent = 'Place order';
  }
});

cart.subscribe(renderSummary);
await loadProducts();
renderSummary();
