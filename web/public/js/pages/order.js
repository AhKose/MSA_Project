// Order detail page: /orders/{orderId}. Stable URL; works when opened directly (no client state needed).
import { api } from '../api.js';
import { renderLayout } from '../layout.js';
import { h, showOnly, productImage, formatDateTime, setTitle } from '../ui.js';

const POLL_INTERVAL_MS = 1000;
const MAX_POLLS = 90; // bounded: ~90 s, then a "check again" button
const ENRICHMENT_POLLS = 20; // after the confirmation: up to ~20 s for its delivery option (order.created.v2)
const STATUS_POLL_INTERVAL_MS = 2000;
const MAX_STATUS_POLLS = 300; // pending cancellation: ~10 min, then a "check again" button

renderLayout(null);

const orderId = decodeURIComponent(location.pathname.split('/')[2] || '');
const $ = (id) => document.querySelector(`[data-testid="${id}"]`);
const loading = $('order-loading');
const notFound = $('order-not-found');
const error = $('order-error');
const content = $('order-content');
const pending = $('notification-pending');
const card = $('notification');
const cancelCard = $('cancellation-notification');
const timeout = $('notification-timeout');
const none = $('notification-none');
const cancelSection = $('cancel-section');
const cancelStart = $('cancel-start');
const cancelConfirm = $('cancel-confirm');
const cancelError = $('cancel-error');
const confirmButton = $('cancel-order-confirm');
const dismissButton = $('cancel-order-dismiss');

const STATUS = {
  CONFIRMED: { title: 'Order confirmed', tone: 'ok' },
  PENDING: { title: 'Order in progress', tone: 'warn' },
  REJECTED: { title: 'Order not placed', tone: 'err' },
  FAILED: { title: 'Order failed', tone: 'err' },
  CANCELLATION_PENDING: { title: 'Cancellation in progress', tone: 'warn' },
  CANCELLED: { title: 'Order cancelled', tone: 'neutral' },
};

// The notification an order status is waiting for. Earlier notifications (e.g. the confirmation of a
// cancelled order) stay visible when they exist.
const EXPECTED_NOTIFICATION = {
  CONFIRMED: { type: 'ORDER_CONFIRMED', waiting: 'Waiting for your confirmation notification. It is delivered asynchronously by the Notifications service.' },
  // While a cancellation is pending, the confirmation is still the latest notification; the cancellation
  // notification is only sent once the cancellation completes.
  CANCELLATION_PENDING: { type: 'ORDER_CONFIRMED', waiting: 'Waiting for your confirmation notification. It is delivered asynchronously by the Notifications service.' },
  CANCELLED: { type: 'ORDER_CANCELLED', waiting: 'Waiting for your cancellation notification. It is delivered asynchronously by the Notifications service.' },
};

// Delivery options as shown to customers.
const DELIVERY_LABELS = { STANDARD: 'Standard', EXPRESS: 'Express' };

let products = new Map();

async function productsBySku() {
  const res = await api.listProducts();
  return res.ok ? new Map(res.body.map((p) => [p.sku, p])) : new Map();
}

function renderOrder(order) {
  const s = STATUS[order.status] || { title: 'Order', tone: 'info' };
  setTitle(`${s.title} ${order.orderId.slice(0, 8)}`);
  $('order-title').textContent = s.title;
  $('order-id').textContent = order.orderId;
  $('order-created').textContent = formatDateTime(order.createdAt);
  // Orders from before delivery options (or an older Orders version) count as Standard.
  $('order-delivery-option').textContent = DELIVERY_LABELS[order.deliveryOption] || DELIVERY_LABELS.STANDARD;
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
  $('order-cancellation-pending').hidden = order.status !== 'CANCELLATION_PENDING';
  renderCancelAction(order);
  showOnly(content, loading, notFound, error, content);
}

// ---- full cancellation ----------------------------------------------------------------------------------

function renderCancelAction(order) {
  cancelSection.hidden = order.status !== 'CONFIRMED';
  cancelStart.hidden = false;
  cancelConfirm.hidden = true;
  cancelError.hidden = true;
  setCancelBusy(false);
}

function setCancelBusy(busy) {
  confirmButton.disabled = busy;
  dismissButton.disabled = busy;
  confirmButton.setAttribute('aria-busy', String(busy));
  confirmButton.textContent = busy ? 'Cancelling…' : 'Yes, cancel order';
}

function showCancelError(message) {
  cancelError.textContent = message;
  cancelError.hidden = false;
}

async function cancelOrder() {
  cancelError.hidden = true;
  setCancelBusy(true);
  const res = await api.cancelOrder(orderId);
  if (res.ok && res.body && res.body.status === 'CANCELLED') {
    showCancelled(res.body);
    return;
  }
  if (res.ok && res.body && res.body.status === 'CANCELLATION_PENDING') {
    // 202: accepted durably; Orders completes it once Inventory confirms the release.
    renderOrder(res.body);
    $('order-cancellation-pending').focus();
    pollNotifications(res.body.status);
    watchPendingCancellation();
    return;
  }
  setCancelBusy(false);
  if (res.status === 404 || res.status === 409) {
    // The order is not (or no longer) cancellable: show its current state and why.
    await load();
    cancelSection.hidden = false;
    cancelStart.hidden = true;
    showCancelError((res.body && res.body.detail) || 'This order cannot be cancelled.');
    return;
  }
  showCancelError('The cancellation could not be submitted right now. Please try again; repeating it never cancels twice.');
}

function showCancelled(order) {
  renderOrder(order);
  const banner = $('order-cancelled-banner');
  banner.hidden = false;
  banner.focus();
  pollNotifications(order.status);
}

// A pending cancellation completes in the background: re-read the order until it is CANCELLED.
let watching = 0;
async function watchPendingCancellation() {
  const mine = ++watching;
  $('cancellation-check').hidden = true;
  for (let attempt = 0; attempt < MAX_STATUS_POLLS; attempt++) {
    await new Promise((r) => setTimeout(r, STATUS_POLL_INTERVAL_MS));
    if (mine !== watching) return;
    const res = await api.getOrder(orderId);
    if (mine !== watching) return;
    // Non-OK answers (e.g. 502 while Orders restarts) keep waiting.
    if (res.ok && res.body && res.body.status !== 'CANCELLATION_PENDING') {
      if (res.body.status === 'CANCELLED') {
        showCancelled(res.body);
      } else {
        renderOrder(res.body);
      }
      return;
    }
  }
  $('cancellation-check').hidden = false;
}
$('cancellation-check-again').addEventListener('click', watchPendingCancellation);

$('cancel-order').addEventListener('click', () => {
  cancelStart.hidden = true;
  cancelError.hidden = true;
  cancelConfirm.hidden = false;
  dismissButton.focus();
});
dismissButton.addEventListener('click', () => {
  cancelConfirm.hidden = true;
  cancelStart.hidden = false;
  $('cancel-order').focus();
});
confirmButton.addEventListener('click', cancelOrder);

// ---- notifications --------------------------------------------------------------------------------------

function fillCard(prefix, n) {
  $(`${prefix}-message`).textContent = n.message;
  $(`${prefix}-type`).textContent = n.type;
  $(`${prefix}-order-id`).textContent = n.orderId;
  $(`${prefix}-created`).textContent = formatDateTime(n.createdAt);
}

/** The confirmation shows the delivery option once Notifications processed order.created.v2 (else it is null). */
function fillDeliveryOption(n) {
  const label = n && DELIVERY_LABELS[n.deliveryOption];
  $('notification-delivery-option').textContent = label || '';
  $('notification-delivery-option').hidden = !label;
  $('notification-delivery-label').hidden = !label;
}

/** Shows every known notification of the order: the cancellation (if any) above the confirmation. */
function showNotifications(list) {
  const confirmed = list.find((n) => n.type === 'ORDER_CONFIRMED');
  const cancelled = list.find((n) => n.type === 'ORDER_CANCELLED');
  if (confirmed) {
    fillCard('notification', confirmed);
    fillDeliveryOption(confirmed);
  }
  if (cancelled) fillCard('cancellation-notification', cancelled);
  card.hidden = !confirmed;
  cancelCard.hidden = !cancelled;
}

let polling = 0;
let expectedStatus = null;
async function pollNotifications(orderStatus) {
  const mine = ++polling;
  expectedStatus = orderStatus;
  const expected = EXPECTED_NOTIFICATION[orderStatus];
  $('notification-pending-text').textContent = expected.waiting;
  showOnly(pending, pending, timeout, none);
  for (let attempt = 0; attempt < MAX_POLLS; attempt++) {
    const res = await api.notificationsForOrder(orderId);
    if (mine !== polling) return;
    // Non-OK answers (e.g. 502 while Notifications restarts) keep the pending state and retry.
    if (res.ok && Array.isArray(res.body)) {
      showNotifications(res.body);
      if (res.body.some((n) => n.type === expected.type)) {
        pending.hidden = true;
        awaitDeliveryOption(mine, res.body);
        return;
      }
    }
    await new Promise((r) => setTimeout(r, POLL_INTERVAL_MS));
  }
  showOnly(timeout, pending, timeout, none);
}

// order.created.v1 and v2 are processed independently: the confirmation may appear (from v1) just before Notifications
// adds the delivery option (from v2). Keep looking quietly for a short while; an older Notifications version never
// adds it, so this is bounded and shows no pending or timeout state.
async function awaitDeliveryOption(mine, list) {
  let current = list;
  for (let attempt = 0; attempt < ENRICHMENT_POLLS; attempt++) {
    const confirmed = current.find((n) => n.type === 'ORDER_CONFIRMED');
    if (!confirmed || confirmed.deliveryOption) return;
    await new Promise((r) => setTimeout(r, POLL_INTERVAL_MS));
    if (mine !== polling) return;
    const res = await api.notificationsForOrder(orderId);
    if (mine !== polling) return;
    if (res.ok && Array.isArray(res.body)) {
      current = res.body;
      showNotifications(current);
    }
  }
}

async function load() {
  showOnly(loading, loading, notFound, error, content);
  if (!/^[0-9a-fA-F-]{36}$/.test(orderId)) {
    showOnly(notFound, loading, notFound, error, content);
    return;
  }
  const [res, productMap] = await Promise.all([api.getOrder(orderId), productsBySku()]);
  products = productMap;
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
  if (res.body.status === 'CANCELLATION_PENDING') {
    watchPendingCancellation();
  }
  if (EXPECTED_NOTIFICATION[res.body.status]) {
    pollNotifications(res.body.status);
  } else {
    polling++; // stop any earlier polling loop
    card.hidden = true;
    cancelCard.hidden = true;
    none.textContent = res.body.status === 'PENDING'
      ? 'A notification is sent once the order is confirmed.'
      : 'No notification is sent for orders that were not confirmed.';
    showOnly(none, pending, timeout, none);
  }
}

$('notification-retry').addEventListener('click', () => pollNotifications(expectedStatus));
$('order-retry').addEventListener('click', load);
load();
