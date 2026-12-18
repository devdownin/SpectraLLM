/** Taille lisible, avec les unités de la langue (« Ko » / « KB »). */
export function formatBytes(bytes: number, lang: string): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return lang.startsWith('fr') ? '0 o' : '0 B';
  const units = lang.startsWith('fr') ? ['o', 'Ko', 'Mo', 'Go', 'To'] : ['B', 'KB', 'MB', 'GB', 'TB'];
  let idx = 0;
  let val = bytes;
  while (val >= 1024 && idx < units.length - 1) {
    val /= 1024;
    idx++;
  }
  const formatted = new Intl.NumberFormat(lang, { maximumFractionDigits: val >= 10 ? 1 : 2 }).format(val);
  return `${formatted} ${units[idx]}`;
}
