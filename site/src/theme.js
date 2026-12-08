const themeKey = 'moerise-site-color-scheme';
const meta = document.querySelector('meta[name="color-scheme"]');
const systemDark = matchMedia('(prefers-color-scheme: dark)');
const themeButton = document.querySelector('[data-theme-toggle]');
const themeSources = document.querySelectorAll('[data-theme-picture] [data-theme-source]');

function systemScheme() {
  return systemDark.matches ? 'dark' : 'light';
}

function applyTheme(override) {
  const scheme = override ?? systemScheme();
  meta.content = override ?? 'light dark';
  for (const source of themeSources) {
    source.media = override ? (scheme === 'dark' ? 'all' : 'not all') : systemDark.media;
  }
  themeButton.setAttribute('aria-label', scheme === 'dark' ? themeButton.dataset.light : themeButton.dataset.dark);
}

function overrideScheme() {
  return meta.content === 'light dark' ? null : meta.content;
}

applyTheme(overrideScheme());
themeButton.hidden = false;
themeButton.addEventListener('click', () => {
  const target = (overrideScheme() ?? systemScheme()) === 'dark' ? 'light' : 'dark';
  const override = target === systemScheme() ? null : target;
  try {
    if (override) localStorage.setItem(themeKey, override);
    else localStorage.removeItem(themeKey);
  } catch {}
  applyTheme(override);
});
systemDark.addEventListener('change', () => applyTheme(overrideScheme()));
window.addEventListener('storage', event => {
  if (event.key === themeKey || event.key === null) {
    const override = event.newValue === 'light' || event.newValue === 'dark' ? event.newValue : null;
    applyTheme(override);
  }
});

const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');
const motionSource = document.querySelector('[data-motion-source]');
const motionButton = document.querySelector('[data-motion-toggle]');
let playbackOverride;

function updatePlayback() {
  const playing = playbackOverride ?? !reducedMotion.matches;
  motionSource.media = playbackOverride === undefined ? reducedMotion.media : (playing ? 'not all' : 'all');
  motionButton.textContent = playing ? motionButton.dataset.pause : motionButton.dataset.play;
}

updatePlayback();
motionButton.hidden = false;
motionButton.addEventListener('click', () => {
  playbackOverride = !(playbackOverride ?? !reducedMotion.matches);
  updatePlayback();
});
reducedMotion.addEventListener('change', updatePlayback);
