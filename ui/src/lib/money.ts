/** Philippine pesos with two decimals: "₱1,234.50". The API sends PHP amounts as numbers with two decimals. */
const PESO = new Intl.NumberFormat('en-PH', { style: 'currency', currency: 'PHP', minimumFractionDigits: 2 });

export function formatPeso(amount: number): string {
  return PESO.format(amount);
}
