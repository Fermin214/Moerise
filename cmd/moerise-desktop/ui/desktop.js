const post = (action, payload = {}) => {
  window.chrome.webview.postMessage(JSON.stringify({ action, ...payload }));
};
const page = location.pathname;
const welcome = document.getElementById('welcome');
const choices = document.getElementById('choose');
const address = document.getElementById('server');
const params = new URLSearchParams(location.search);
const field = document.getElementById('origin');
const error = document.getElementById('error');
field.value = params.get('origin') || '';

document.querySelectorAll('[data-action="local"], #offline button[data-action]').forEach(button => {
  button.addEventListener('click', () => post(button.dataset.action));
});
function clearError() {
  error.hidden = true;
  field.removeAttribute('aria-invalid');
  field.removeAttribute('aria-describedby');
}

function showAddress(open) {
  choices.hidden = open;
  address.hidden = !open;
  clearError();
  if (open) field.focus();
  else choices.querySelector('[data-action="server"]').focus();
}

if (page === '/choose' || page === '/server') {
  welcome.hidden = false;
  if (page === '/server') showAddress(true);
  else choices.hidden = false;
} else if (page === '/offline') {
  document.getElementById('offline').hidden = false;
}

choices.querySelector('[data-action="server"]').addEventListener('click', () => showAddress(true));
address.querySelector('[data-action="back"]').addEventListener('click', () => {
  if (page === '/choose') showAddress(false);
  else post('back');
});
field.addEventListener('input', clearError);
document.querySelector('form').addEventListener('submit', event => {
  event.preventDefault();
  post('connect', { origin: field.value });
});
window.chrome.webview.addEventListener('message', event => {
  const response = event.data;
  if (address.hidden || response?.type !== 'server-address-error' || typeof response.message !== 'string') return;
  error.textContent = response.message;
  error.hidden = false;
  field.setAttribute('aria-invalid', 'true');
  field.setAttribute('aria-describedby', 'error');
  field.focus();
});
