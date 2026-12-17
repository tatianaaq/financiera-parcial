import type { Installment } from '../types/models';

export function isJudicialInstallment(row: Installment): boolean {
  if (row.status === 'PAGADA' || Number(row.outstanding) <= 0) return false;
  const due = String(row.dueDate || '').slice(0, 10);
  if (!/^\d{4}-\d{2}-\d{2}$/.test(due)) return false;
  const parts = new Intl.DateTimeFormat('en-US', {
    timeZone: 'America/Lima', year: 'numeric', month: '2-digit', day: '2-digit'
  }).formatToParts(new Date());
  const part = (type: string) => parts.find(p => p.type === type)?.value ?? '';
  const today = `${part('year')}-${part('month')}-${part('day')}`;
  return (Date.parse(today) - Date.parse(due)) / 86400000 > 360;
}
