// Order detail page: /orders/{orderId}. Stable URL; works when opened directly (no client state needed).
import { api } from '../api.js';
import { renderLayout } from '../layout.js';
import { h, showOnly, productImage, formatDateTime, setTitle } from '../ui.js';

const POLL_INTERVAL_MS = 1000;
const MAX_POLLS = 90; // bounded: ~90 s, then a "check again" button

renderLayout(null);

const orderId = decodeURIComponent(location.pathname.split('/')[2] || '');
const $ = (id) => document.querySelector(`[data-testid="${id}"]`);
const loading = $('order-loading');
const notFound = $('order-not-found');
const error = $('order-error');
const content = $('order-content');
const pending = $('notification-pending');
const card = $('notification');
const timeout = $('notification-timeout');
const none = $('notification-none');
const cancelButton = $('order-cancel');
const cancelError = $('order-cancel-error');

const STATUS = {
  CONFIRMED: { title: 'Order confirmed', tone: 'ok' },
  CANCELLATION_PENDING: { title: 'Cancellation in progress', tone: 'warn' },
  CANCELLED: { title: 'Order cancelled', tone: 'info' },
  PENDING: { title: 'Order in progress', tone: 'warn' },
  REJECTED: { title: 'Order not placed', tone: 'err' },
  FAILED: { title: 'Order failed', tone: 'err' },
};

async function productsBySku() {
  const res = await api.listProducts();
  return res.ok ? new Map(res.body.map((p) => [p.sku, p])) : new Map();
}

function renderStatus(order) {
  const s = STATUS[order.status] || { title: 'Order', tone: 'info' };
  setTitle(`${s.title} ${order.orderId.slice(0, 8)}`);
  $('order-title').textContent = s.title;
  const status = $('order-status');
  status.textContent = order.status;
  status.className = `badge badge-${s.tone}`;
  $('order-cancel-actions').hidden = order.status !== 'CONFIRMED';
  if (order.status === 'CONFIRMED' || order.status === 'CANCELLED') {
    pollNotification(order.status === 'CANCELLED' ? 'ORDER_CANCELLED' : 'ORDER_CONFIRMED');
  } else {
    polling++;
    if (order.status === 'CANCELLATION_PENDING') {
      none.textContent = 'We’ll notify you when your cancellation is complete.';
      waitForCancellation();
    } else {
      none.textContent = order.status === 'PENDING'
        ? 'A notification is sent once the order is confirmed.'
        : 'No notification is sent for orders that were not confirmed.';
    }
    showOnly(none, pending, card, timeout, none);
  }
}

function renderOrder(order, products) {
  renderStatus(order);
  $('order-id').textContent = order.orderId;
  $('order-created').textContent = formatDateTime(order.createdAt);
  $('order-delivery-option').textContent = order.deliveryOption === 'EXPRESS' ? 'Express' : 'Standard';
  $('order-items').replaceChildren(...order.items.map((i) => {
    const p = products.get(i.sku);
    return h('li', { dataset: { testid: `order-item-${i.sku}` } },
      p ? productImage(p) : h('img', { src: '/images/placeholder.svg', alt: '' }),
      h('div', {},
        p ? h('a', { href: `/products/${encodeURIComponent(i.sku)}`, dataset: { testid: `order-item-name-${i.sku}` } }, p.name)
          : h('span', { dataset: { testid: `order-item-name-${i.sku}` } }, i.sku),
        h('div', { class: 'muted mono' }, i.sku)),
      h('span', { class: 'mono', dataset: { testid: `order-item-qty-${i.sku}` } }, `× ${i.quantity}`));
  }));
  const justPlaced = sessionStorage.getItem('msa-demo.just-placed') === order.orderId;
  if (justPlaced) sessionStorage.removeItem('msa-demo.just-placed');
  $('order-placed-banner').hidden = !(justPlaced && order.status === 'CONFIRMED');
  showOnly(content, loading, notFound, error, content);
}

function showNotification(n) {
  $('notification-message').textContent = n.message;
  $('notification-type').textContent = n.type;
  $('notification-order-id').textContent = n.orderId;
  $('notification-created').textContent = formatDateTime(n.createdAt);
  showOnly(card, pending, card, timeout, none);
}

let polling = 0;
let notificationType;
const pollDelay = () => new Promise((resolve) => setTimeout(resolve, POLL_INTERVAL_MS));

async function waitForCancellation() {
  const mine = polling;
  while (mine === polling) {
    await pollDelay();
    const res = await api.getOrder(orderId).catch(() => ({ ok: false }));
    if (mine === polling && res.ok && res.body.status === 'CANCELLED') {
      renderStatus(res.body);
      return;
    }
  }
}

async function pollNotification(type) {
  notificationType = type;
  const mine = ++polling;
  $('notification-wait-message').textContent = type === 'ORDER_CANCELLED'
    ? 'Waiting for your cancellation notification.'
    : 'Waiting for your confirmation notification. It is delivered asynchronously by the Notifications service.';
  showOnly(pending, pending, card, timeout, none);
  let awaitingEnrichment = false;
  for (let attempt = 0; mine === polling && (attempt < MAX_POLLS || awaitingEnrichment); attempt++) {
    const res = await api.notificationsForOrder(orderId).catch(() => ({ ok: false }));
    if (mine !== polling) return;
    // Non-OK answers (e.g. 502 while Notifications restarts) keep the pending state and retry.
    const notification = res.ok && Array.isArray(res.body) && res.body.find((n) => n.type === type);
    if (notification) {
      const enriched = type !== 'ORDER_CONFIRMED' || notification.deliveryOption;
      if (enriched || !awaitingEnrichment) showNotification(notification);
      if (enriched) return;
      awaitingEnrichment = true;
    }
    await new Promise((resolve) => setTimeout(resolve, awaitingEnrichment ? 5000 : POLL_INTERVAL_MS));
  }
  if (mine === polling) showOnly(timeout, pending, card, timeout, none);
}

async function load() {
  showOnly(loading, loading, notFound, error, content);
  if (!/^[0-9a-fA-F-]{36}$/.test(orderId)) {
    showOnly(notFound, loading, notFound, error, content);
    return;
  }
  const [res, products] = await Promise.all([api.getOrder(orderId), productsBySku()]);
  if (res.status === 404 || res.status === 400) {
    setTitle('Order not found');
    showOnly(notFound, loading, notFound, error, content);
    return;
  }
  if (!res.ok) {
    showOnly(error, loading, notFound, error, content);
    return;
  }
  renderOrder(res.body, products);
}

cancelButton.addEventListener('click', async () => {
  cancelButton.disabled = true;
  cancelButton.textContent = 'Cancelling…';
  cancelError.hidden = true;
  const res = await api.cancelOrder(orderId);
  if (res.ok) {
    $('order-placed-banner').hidden = true;
    renderStatus(res.body);
  } else {
    cancelError.textContent = 'The order could not be cancelled. Please try again.';
    cancelError.hidden = false;
  }
  cancelButton.textContent = 'Cancel order';
  cancelButton.disabled = false;
});

$('notification-retry').addEventListener('click', () => pollNotification(notificationType));
$('order-retry').addEventListener('click', load);
load();
