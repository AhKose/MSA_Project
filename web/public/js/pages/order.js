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
  CANCELLATION_PENDING: { title: 'Cancellation in progress', tone: 'warn' },
  CANCELLED: { title: 'Order cancelled', tone: 'info' },
};
// Statuses whose page shows (or waits for) the ORDER_CANCELLED notification.
const CANCELLING = new Set(['CANCELLATION_PENDING', 'CANCELLED']);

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
  // Stored by Orders since checkout offered a choice; hidden if an older Orders does not return it.
  showDeliveryOption('order-delivery-option', order.deliveryOption);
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
  // Only a confirmed order can be cancelled (in full). An accepted cancellation completes on its own.
  cancelSection.hidden = order.status !== 'CONFIRMED';
  $('cancel-in-progress').hidden = order.status !== 'CANCELLATION_PENDING';
  showCancelStep('start');
  showOnly(content, loading, notFound, error, content);
  if (order.status === 'CANCELLATION_PENDING') {
    watchPendingCancellation();
  } else {
    watching++; // stop a running watch
  }
}

const DELIVERY_LABELS = { STANDARD: 'Standard', EXPRESS: 'Express' };

function showDeliveryOption(testid, option) {
  const label = DELIVERY_LABELS[option];
  $(testid).textContent = label || '';
  $(testid).hidden = !label;
  $(`${testid}-label`).hidden = !label;
}

function fillNotification(prefix, n) {
  $(`${prefix}-message`).textContent = n.message;
  $(`${prefix}-type`).textContent = n.type;
  $(`${prefix}-order-id`).textContent = n.orderId;
  $(`${prefix}-created`).textContent = formatDateTime(n.createdAt);
  // The confirmation carries the delivery option once Notifications has processed order.created.v2.
  if (prefix === 'notification') showDeliveryOption('notification-delivery-option', n.deliveryOption);
}

// A confirmation can first appear without its delivery option (order.created.v1 processed before v2) and is then
// enriched in place. Keep polling that long; with an older Orders that publishes only v1 it never comes, so stop
// quietly after ENRICH_POLLS more polls.
const ENRICH_POLLS = 10;

// Confirmed orders show their ORDER_CONFIRMED notification. Cancelled (or cancelling) orders keep showing it and
// also show, or wait for, their ORDER_CANCELLED notification. Each one has its own pending state until the
// Notifications API returns it. The cancellation notification only exists once the order is CANCELLED.
let polling = 0;
async function pollNotifications() {
  const mine = ++polling;
  const wantCancellation = CANCELLING.has(currentOrder.status);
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
  let plainSince = null; // poll at which a confirmation without delivery option was first seen
  for (let attempt = 0; attempt < MAX_POLLS; attempt++) {
    const res = await api.notificationsForOrder(orderId);
    if (mine !== polling) return;
    // Non-OK answers (e.g. 502 while Notifications restarts) keep the pending state and retry.
    if (res.ok && Array.isArray(res.body)) {
      confirmed = res.body.find((n) => n.type === 'ORDER_CONFIRMED') || confirmed;
      cancelled = res.body.find((n) => n.type === 'ORDER_CANCELLED') || cancelled;
      render(false);
      if (confirmed && !confirmed.deliveryOption && plainSince === null) plainSince = attempt;
      const confirmationDone = confirmed && (confirmed.deliveryOption || attempt - plainSince >= ENRICH_POLLS);
      if (confirmationDone && (!wantCancellation || cancelled)) return;
    }
    await new Promise((r) => setTimeout(r, POLL_INTERVAL_MS));
  }
  // Warn only about notifications that are missing; a confirmation without delivery option is complete enough.
  render(!confirmed || (wantCancellation && !cancelled));
}

function showNoNotification(status) {
  polling++; // stop any running poll
  none.textContent = status === 'PENDING'
    ? 'A notification is sent once the order is confirmed.'
    : 'No notification is sent for orders that were not confirmed.';
  showOnly(none, pending, card, cancelPending, cancelCard, timeout, none);
}

// While a cancellation is pending, Orders completes it on its own (it retries Inventory). The page re-reads the
// order until its status changes, with no user action and no new cancel request. Unbounded on purpose: Inventory
// may be away for a while. The interval grows to WATCH_MAX_MS. Temporary errors keep watching.
const WATCH_FIRST_MS = 1000;
const WATCH_MAX_MS = 5000;
let watching = 0;
async function watchPendingCancellation() {
  const mine = ++watching;
  let delay = WATCH_FIRST_MS;
  for (;;) {
    await new Promise((r) => setTimeout(r, delay));
    if (mine !== watching) return;
    const res = await api.getOrder(orderId);
    if (mine !== watching) return;
    if (res.ok && res.body && res.body.status !== 'CANCELLATION_PENDING') {
      renderOrder(res.body);
      pollNotifications();
      if (res.body.status === 'CANCELLED') toast('Cancellation complete. All items were returned to stock.');
      return;
    }
    delay = Math.min(Math.round(delay * 1.5), WATCH_MAX_MS);
  }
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
  // 200: done. 202: accepted durably, Orders completes it once Inventory has confirmed the release.
  if ((res.status === 200 || res.status === 202) && res.body && CANCELLING.has(res.body.status)) {
    renderOrder(res.body); // a pending order starts the status watch
    pollNotifications();
    toast(res.body.status === 'CANCELLED'
      ? 'Order cancelled. All items were returned to stock.'
      : 'Cancellation accepted. It completes automatically; this page updates by itself.');
    return;
  }
  if (res.status === 409 || res.status === 404) {
    // The order is not in the state this page showed (never confirmed, or gone): show its current state.
    toast(res.status === 409 ? 'Only confirmed orders can be cancelled.' : 'This order no longer exists.');
    load();
    return;
  }
  // Gateway or network error: the request may or may not have reached Orders. Ask Orders what happened.
  const now = await api.getOrder(orderId);
  if (now.ok && now.body && CANCELLING.has(now.body.status)) {
    renderOrder(now.body);
    pollNotifications();
    return;
  }
  setCancelBusy(false);
  $('cancel-error-detail').textContent = res.status === 0
    ? res.body.detail
    : 'The order is still confirmed and its items are still reserved. Please try again.';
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
  if (res.body.status === 'CONFIRMED' || CANCELLING.has(res.body.status)) {
    pollNotifications();
  } else {
    showNoNotification(res.body.status);
  }
}

$('notification-retry').addEventListener('click', pollNotifications);
$('order-retry').addEventListener('click', load);
load();
