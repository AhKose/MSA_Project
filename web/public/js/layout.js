// Shared header (navigation + live cart count) and footer, rendered into every page.
import { h, STORE_NAME } from './ui.js';
import * as cart from './cart-store.js';

export function renderLayout(current) {
  const count = h('span', { class: 'cart-count', dataset: { testid: 'cart-count' }, 'aria-label': 'items in cart' });
  const updateCount = () => { count.textContent = String(cart.count()); };
  updateCount();
  cart.subscribe(updateCount);

  const link = (href, label, key, ...extra) => h('a', {
    href, dataset: { testid: `nav-${key}` }, 'aria-current': current === key ? 'page' : null,
  }, label, ...extra);

  document.getElementById('site-header').replaceWith(h('header', { class: 'site-header' },
    h('div', { class: 'inner' },
      h('a', { href: '/', class: 'brand', dataset: { testid: 'nav-home' } },
        h('span', { class: 'brand-mark', 'aria-hidden': 'true' }, 'SD'),
        h('span', {}, STORE_NAME, h('small', {}, 'Microservices research demo'))),
      h('nav', { class: 'site-nav', 'aria-label': 'Main' },
        link('/', 'Shop', 'shop'),
        link('/cart', 'Cart', 'cart', count)))));

  document.getElementById('site-footer').replaceWith(h('footer', { class: 'site-footer' },
    h('div', { class: 'inner' },
      h('span', {}, `${STORE_NAME} is a research demo. No payment is taken and nothing is shipped.`),
      h('span', {}, 'Product illustrations: original artwork for this demo, CC0.'))));
}
