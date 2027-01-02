export function bindSearchInput(input, handlers, { signal, delay = 0 } = {}) {
  const onInput = typeof handlers === 'function' ? handlers : handlers.onInput;
  const onSubmit = typeof handlers === 'function' ? handlers : (handlers.onSubmit || handlers.onInput);
  let timer = null, composing = false;
  const cancel = () => { clearTimeout(timer); timer = null; };
  const fireInput = () => {
    cancel();
    if (composing) return;
    if (delay > 0) timer = setTimeout(() => { timer = null; onInput?.(input.value); }, delay);
    else onInput?.(input.value);
  };
  input.addEventListener('compositionstart', () => { composing = true; cancel(); }, { signal });
  input.addEventListener('compositionend', () => { composing = false; fireInput(); }, { signal });
  input.addEventListener('input', event => { if (!event.isComposing) fireInput(); }, { signal });
  input.addEventListener('keydown', event => {
    if (event.key !== 'Enter' || composing || event.isComposing || event.keyCode === 229) return;
    event.preventDefault();
    cancel();
    onSubmit?.(input.value);
  }, { signal });
  signal?.addEventListener('abort', cancel, { once: true });
  return { cancel };
}
