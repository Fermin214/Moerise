const current = document.getElementById(location.pathname.slice(1));
if (current) current.hidden = false;

const post = (action, payload = {}) => {
  window.chrome.webview.postMessage(JSON.stringify({ action, ...payload }));
};
const params = new URLSearchParams(location.search);
const field = document.getElementById('origin');
const error = document.getElementById('error');
field.value = params.get('origin') || '';

document.querySelectorAll('button[data-action]').forEach(button => {
  button.addEventListener('click', () => post(button.dataset.action));
});
field.addEventListener('input', () => {
  error.hidden = true;
  field.removeAttribute('aria-invalid');
  field.removeAttribute('aria-describedby');
});
document.querySelector('form').addEventListener('submit', event => {
  event.preventDefault();
  post('connect', { origin: field.value });
});
window.chrome.webview.addEventListener('message', event => {
  const response = event.data;
  if (current?.id !== 'server' || response?.type !== 'server-address-error' || typeof response.message !== 'string') return;
  error.textContent = response.message;
  error.hidden = false;
  field.setAttribute('aria-invalid', 'true');
  field.setAttribute('aria-describedby', 'error');
  field.focus();
});
if (current?.id === 'server') field.focus();
