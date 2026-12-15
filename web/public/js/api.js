// HTTP access to the real service APIs through the nginx gateway (same origin).
// Every call resolves to { ok, status, body } and never throws for HTTP or network errors.

async function request(method, path, body) {
  let response;
  let text;
  try {
    response = await fetch(path, {
      method,
      headers: body
        ? { 'Content-Type': 'application/json', Accept: 'application/json, application/problem+json' }
        : { Accept: 'application/json, application/problem+json' },
      body: body ? JSON.stringify(body) : undefined,
      cache: 'no-store',
    });
    text = await response.text();
  } catch (e) {
    return { ok: false, status: 0, body: { title: 'Network error', detail: 'The store could not be reached. Check your connection and try again.' } };
  }
  let parsed = null;
  if (text) {
    try { parsed = JSON.parse(text); } catch { parsed = { detail: text }; }
  }
  return { ok: response.ok, status: response.status, body: parsed };
}

const enc = encodeURIComponent;

export const api = {
  // Inventory (read-only through the gateway)
  listProducts: () => request('GET', '/api/products'),
  getProduct: (sku) => request('GET', `/api/products/${enc(sku)}`),
  // Orders
  checkout: (payload) => request('POST', '/api/checkout', payload),
  getOrder: (orderId) => request('GET', `/api/orders/${enc(orderId)}`),
  cancelOrder: (orderId) => request('POST', `/api/orders/${enc(orderId)}/cancel`),
  // Notifications
  notificationsForOrder: (orderId) => request('GET', `/api/notifications?orderId=${enc(orderId)}`),
};
