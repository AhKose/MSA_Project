// Order detail page: /orders/{orderId}. Stable URL; works when opened directly (no client state needed).
// A CONFIRMED order can be cancelled in full here (POST /api/orders/{orderId}/cancel).
import { api } from '../api.js';
import { renderLayout } from '../layout.js';
import { h, showOnly, productImage, formatDateTime, setTitle, toast } from '../ui.js';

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
const cancelPending = $('cancel-notification-pending');
const cancelCard = $('cancel-notification');
const timeout = $('notification-timeout');
const none = $('notification-none');
const cancelSection = $('cancel-section');
const cancelStart = $('cancel-start');
const cancelConfirm = $('cancel-confirm');
const cancelError = $('cancel-error');
const cancelButton = $('cancel-order');
const confirmButton = $('cancel-order-confirm');
const dismissButton = $('cancel-order-dismiss');

const STATUS = {
  CONFIRMED: { title: 'Order confirmed', tone: 'ok' },
  PENDING: { title: 'Order in progress', tone: 'warn' },
  REJECTED: { title: 'Order not placed', tone: 'err' },
  FAILED: { title: 'Order failed', tone: 'err' },
  CANCELLED: { title: 'Order cancelled', tone: 'info' },
};

let currentOrder = null;
let products = new Map();

async function productsBySku() {
  const res = await api.listProducts();
  return res.ok ? new Map(res.body.map((p) => [p.sku, p])) : new Map();
}

function renderOrder(order) {
  currentOrder = order;
  const s = STATUS[order.status] || { title: 'Order', tone: 'info' };
  setTitle(`${s.title} ${order.orderId.slice(0, 8)}`);
  $('order-title').textContent = s.title;
  $('order-id').textContent = order.orderId;
  $('order-created').textContent = formatDateTime(order.createdAt);
  const status = $('order-status');
  status.textContent = order.status;
  status.className = `badge badge-${s.tone}`;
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
  // Only a confirmed order can be cancelled (in full).
  cancelSection.hidden = order.status !== 'CONFIRMED';
  showCancelStep('start');
  showOnly(content, loading, notFound, error, content);
}

function fillNotification(prefix, n) {
  $(`${prefix}-message`).textContent = n.message;
  $(`${prefix}-type`).textContent = n.type;
  $(`${prefix}-order-id`).textContent = n.orderId;
  $(`${prefix}-created`).textContent = formatDateTime(n.createdAt);
}

// Confirmed orders show their ORDER_CONFIRMED notification. Cancelled orders keep showing it and also show
// their ORDER_CANCELLED notification. Each one has its own pending state until the Notifications API returns it.
let polling = 0;
async function pollNotifications() {
  const mine = ++polling;
  const wantCancellation = currentOrder.status === 'CANCELLED';
  let confirmed = null;
  let cancelled = null;
  const render = (timedOut) => {
    if (confirmed) fillNotification('notification', confirmed);
    if (cancelled) fillNotification('cancel-notification', cancelled);
    card.hidden = !confirmed;
    pending.hidden = Boolean(confirmed) || timedOut;
    cancelCard.hidden = !cancelled;
    cancelPending.hidden = !wantCancellation || Boolean(cancelled) || timedOut;
    timeout.hidden = !timedOut;
    none.hidden = true;
  };
  render(false);
  for (let attempt = 0; attempt < MAX_POLLS; attempt++) {
    const res = await api.notificationsForOrder(orderId);
    if (mine !== polling) return;
    // Non-OK answers (e.g. 502 while Notifications restarts) keep the pending state and retry.
    if (res.ok && Array.isArray(res.body)) {
      confirmed = res.body.find((n) => n.type === 'ORDER_CONFIRMED') || confirmed;
      cancelled = res.body.find((n) => n.type === 'ORDER_CANCELLED') || cancelled;
      render(false);
      if (confirmed && (!wantCancellation || cancelled)) return;
    }
    await new Promise((r) => setTimeout(r, POLL_INTERVAL_MS));
  }
  render(true);
}

function showNoNotification(status) {
  polling++; // stop any running poll
  none.textContent = status === 'PENDING'
    ? 'A notification is sent once the order is confirmed.'
    : 'No notification is sent for orders that were not confirmed.';
  showOnly(none, pending, card, cancelPending, cancelCard, timeout, none);
}

// ---- full cancellation ------------------------------------------------------------------------------------

function showCancelStep(step) {
  cancelStart.hidden = step !== 'start';
  cancelConfirm.hidden = step !== 'confirm';
  cancelError.hidden = true;
  setCancelBusy(false);
}

function setCancelBusy(busy) {
  confirmButton.disabled = busy;
  dismissButton.disabled = busy;
  confirmButton.textContent = busy ? 'Cancelling…' : 'Yes, cancel order';
}

async function cancelOrder() {
  setCancelBusy(true);
  cancelError.hidden = true;
  const res = await api.cancelOrder(orderId);
  if (res.ok && res.body && res.body.status === 'CANCELLED') {
    renderOrder(res.body);
    pollNotifications();
    toast('Order cancelled. All items were returned to stock.');
    return;
  }
  if (res.status === 409 || res.status === 404) {
    // The order is not in the state this page showed (never confirmed, or gone): show its current state.
    toast(res.status === 409 ? 'Only confirmed orders can be cancelled.' : 'This order no longer exists.');
    load();
    return;
  }
  // Inventory unavailable (503), gateway or network error: nothing changed, the user can retry.
  setCancelBusy(false);
  $('cancel-error-detail').textContent = res.status === 0
    ? res.body.detail
    : 'Nothing was changed: the order is still confirmed and its items are still reserved. Please try again.';
  cancelError.hidden = false;
}

cancelButton.addEventListener('click', () => {
  showCancelStep('confirm');
  dismissButton.focus();
});
dismissButton.addEventListener('click', () => {
  showCancelStep('start');
  cancelButton.focus();
});
confirmButton.addEventListener('click', cancelOrder);

// ---- loading ------------------------------------------------------------------------------------------------

async function load() {
  showOnly(loading, loading, notFound, error, content);
  if (!/^[0-9a-fA-F-]{36}$/.test(orderId)) {
    showOnly(notFound, loading, notFound, error, content);
    return;
  }
  const [res, catalog] = await Promise.all([api.getOrder(orderId), productsBySku()]);
  products = catalog;
  if (res.status === 404 || res.status === 400) {
    setTitle('Order not found');
    showOnly(notFound, loading, notFound, error, content);
    return;
  }
  if (!res.ok) {
    showOnly(error, loading, notFound, error, content);
    return;
  }
  renderOrder(res.body);
  if (res.body.status === 'CONFIRMED' || res.body.status === 'CANCELLED') {
    pollNotifications();
  } else {
    showNoNotification(res.body.status);
  }
}

$('notification-retry').addEventListener('click', pollNotifications);
$('order-retry').addEventListener('click', load);
load();
