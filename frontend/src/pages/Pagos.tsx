import { useEffect, useMemo, useState, type FormEvent } from 'react';
import { QRCodeSVG } from 'qrcode.react';
import { api, money } from '../api/api';
import type { Installment, Loan, Me } from '../types/models';
import './Pagos.css';

type PaymentMode = 'CASH' | 'TRANSFER' | 'MERCADO_PAGO';
type PaymentHistory = {
  id: number;
  paidAt: string;
  amount: number;
  cashRoundingAdjustment?: number;
  method: string;
  installmentId: number;
  installmentNumber?: number;
  reference?: string | null;
  status: string;
  receipt?: string | null;
};
type Checkout = {
  orderId: number;
  loanId: number;
  installmentId: number;
  amount: number;
  status: string;
  checkoutUrl: string;
};

const MAX_RECEIPT_SIZE = 5 * 1024 * 1024;
const RECEIPT_TYPES = ['application/pdf', 'image/jpeg', 'image/png', 'image/webp'];

function errorMessage(error: unknown) {
  return error instanceof Error ? error.message : 'No se pudo completar la operación.';
}

function dateLabel(value?: string | null) {
  if (!value) return '—';
  const date = new Date(`${value.slice(0, 10)}T00:00:00`);
  return Number.isNaN(date.getTime()) ? value : date.toLocaleDateString('es-PE', { dateStyle: 'medium' });
}

function modeLabel(value: string) {
  if (value === 'CASH' || value === 'EFECTIVO') return 'Efectivo';
  if (value === 'TRANSFER' || value === 'TRANSFERENCIA') return 'Transferencia';
  if (value === 'MERCADO_PAGO') return 'Mercado Pago';
  return value || '—';
}

function installmentAlertLabel(loan: Loan) {
  if (loan.status === 'PAGADO' || loan.status === 'PAGADA' || loan.installmentAlert === 'PAGADA') return 'Pagada';
  if (loan.installmentAlert === 'MOROSO' || loan.hasOverdueInstallments) return 'Moroso';
  if (loan.installmentAlert === 'VENCE_HOY' || loan.hasDueToday) return 'Vence hoy';
  if (loan.installmentAlert === 'VENCE_SEMANA' || loan.hasDueThisWeek) return 'Vence esta semana';
  return '—';
}

function installmentAlertClass(loan: Loan) {
  const alert = installmentAlertLabel(loan);
  if (alert === 'Pagada') return 'paid';
  if (alert === 'Moroso') return 'overdue';
  if (alert === 'Vence hoy') return 'today';
  if (alert === 'Vence esta semana') return 'week';
  return 'normal';
}

export function Pagos({ me, notify }: { me: Me; notify: (message: string, error?: boolean) => void }) {
  const [loans, setLoans] = useState<Loan[]>([]);
  const [selectedLoanId, setSelectedLoanId] = useState('');
  const [nameFilter, setNameFilter] = useState('');
  const [documentFilter, setDocumentFilter] = useState('');
  const [documentTypeFilter, setDocumentTypeFilter] = useState('TODOS');
  const [installments, setInstallments] = useState<Installment[]>([]);
  const [history, setHistory] = useState<PaymentHistory[]>([]);
  const [installmentId, setInstallmentId] = useState('');
  const [mode, setMode] = useState<PaymentMode>('CASH');
  const [partial, setPartial] = useState(false);
  const [amount, setAmount] = useState('');
  const [payerEmail, setPayerEmail] = useState('');
  const [reference, setReference] = useState('');
  const [referenceCode, setReferenceCode] = useState('');
  const [receipt, setReceipt] = useState<File | null>(null);
  const [checkout, setCheckout] = useState<Checkout | null>(null);
  const [receiptInfo, setReceiptInfo] = useState<{ payment: PaymentHistory; loan: Loan } | null>(null);
  const [loading, setLoading] = useState(true);
  const [detailLoading, setDetailLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [loadError, setLoadError] = useState('');
  const [refreshKey, setRefreshKey] = useState(0);

  const hasLoanSearch = Boolean(nameFilter.trim() || documentFilter.trim() || documentTypeFilter !== 'TODOS');
  const visibleLoans = useMemo(() => {
    const candidates = hasLoanSearch
      ? loans
      : loans.filter(loan => loan.status === 'ACTIVO' && (loan.hasCurrentMonthInstallments || loan.hasOverdueInstallments));
    const name = nameFilter.trim().toLocaleLowerCase('es-PE');
    const document = documentFilter.replace(/\D/g, '');
    return candidates.filter(loan => {
      const matchesName = !name || loan.client.toLocaleLowerCase('es-PE').includes(name);
      const loanDocument = String(loan.borrowerDocument || loan.dni || '');
      const matchesDocument = !document || loanDocument.includes(document) || String(loan.responsibleDni || '').includes(document);
      const matchesType = documentTypeFilter === 'TODOS' || loan.documentType === documentTypeFilter;
      return matchesName && matchesDocument && matchesType;
    });
  }, [loans, hasLoanSearch, nameFilter, documentFilter, documentTypeFilter]);

  useEffect(() => {
    let current = true;
    api<Loan[]>('/loans')
      .then(data => {
        if (!current) return;
        const initialLoans = data.filter(loan => loan.status === 'ACTIVO' && (loan.hasCurrentMonthInstallments || loan.hasOverdueInstallments));
        setLoans(data);
        if (!initialLoans.length) {
          setInstallments([]);
          setHistory([]);
          setInstallmentId('');
          setSelectedLoanId('');
          setDetailLoading(false);
        } else {
          setDetailLoading(true);
        }
        setSelectedLoanId(previous => initialLoans.some(loan => String(loan.id) === previous)
          ? previous : initialLoans.length ? String(initialLoans[0].id) : '');
        setLoadError('');
      })
      .catch(error => { if (current) setLoadError(errorMessage(error)); })
      .finally(() => { if (current) setLoading(false); });
    return () => { current = false; };
  }, [refreshKey]);

  useEffect(() => {
    if (visibleLoans.some(loan => String(loan.id) === selectedLoanId)) return;
    if (!visibleLoans.length) {
      if (selectedLoanId) {
        setSelectedLoanId('');
        setInstallments([]);
        setHistory([]);
        setInstallmentId('');
        setAmount('');
        setCheckout(null);
        setDetailLoading(false);
      }
      return;
    }
    setSelectedLoanId(String(visibleLoans[0].id));
    setDetailLoading(true);
    setInstallments([]);
    setHistory([]);
    setInstallmentId('');
    setAmount('');
    setCheckout(null);
  }, [visibleLoans, selectedLoanId]);

  useEffect(() => {
    if (!receiptInfo) return;
    const frame = window.requestAnimationFrame(() => window.print());
    const closeAfterPrint = () => setReceiptInfo(null);
    window.addEventListener('afterprint', closeAfterPrint);
    return () => {
      window.cancelAnimationFrame(frame);
      window.removeEventListener('afterprint', closeAfterPrint);
    };
  }, [receiptInfo]);

  useEffect(() => {
    if (!selectedLoanId) return;
    let current = true;
    Promise.all([
      api<Installment[]>(`/loans/${selectedLoanId}/schedule`),
      api<PaymentHistory[]>(`/loans/${selectedLoanId}/payments`)
    ]).then(([schedule, payments]) => {
      if (!current) return;
      setInstallments(schedule);
      setHistory(payments);
      const nextInstallmentId = String(schedule.find(row => Number(row.outstanding) > 0)?.id ?? '');
      setInstallmentId(nextInstallmentId);
      const nextInstallment = schedule.find(row => String(row.id) === nextInstallmentId);
      setAmount(nextInstallment ? Number(nextInstallment.outstanding).toFixed(2) : '');
      setLoadError('');
    }).catch(error => { if (current) setLoadError(errorMessage(error)); })
      .finally(() => { if (current) setDetailLoading(false); });
    return () => { current = false; };
  }, [selectedLoanId, refreshKey]);

  const selectedLoan = loans.find(loan => String(loan.id) === selectedLoanId);
  const openInstallments = useMemo(() => installments.filter(row => Number(row.outstanding) > 0), [installments]);
  const selectedInstallment = installments.find(row => String(row.id) === installmentId);
  const balance = Number(selectedInstallment?.outstanding ?? 0);
  const cashPayoff = Number(selectedInstallment?.cashPayoff ?? balance);
  const completeCharge = mode === 'CASH' ? cashPayoff : balance;
  const cashAdjustment = Math.round((balance - cashPayoff) * 100) / 100;
  const parsedAmount = partial ? Number(amount) : balance;
  const amountInCents = Math.round(parsedAmount * 100);
  const validAmount = Number.isFinite(parsedAmount) && parsedAmount > 0
    && Math.abs(parsedAmount * 100 - amountInCents) < 0.000001
    && amountInCents <= Math.round(balance * 100)
    && (mode !== 'CASH' || !partial || amountInCents % 10 === 0);
  const validPayerEmail = /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(payerEmail.trim());

  function chooseInstallment(value: string) {
    setInstallmentId(value);
    const nextInstallment = installments.find(row => String(row.id) === value);
    setAmount(nextInstallment ? Number(nextInstallment.outstanding).toFixed(2) : '');
    setPartial(false);
    setCheckout(null);
  }

  function chooseLoan(loan: Loan) {
    if (String(loan.id) === selectedLoanId) return;
    setDetailLoading(true);
    setInstallments([]);
    setHistory([]);
    setInstallmentId('');
    setAmount('');
    setCheckout(null);
    setSelectedLoanId(String(loan.id));
  }

  function clearLoanFilters() {
    setNameFilter('');
    setDocumentFilter('');
    setDocumentTypeFilter('TODOS');
  }

  function setPaymentMode(value: PaymentMode) {
    setMode(value);
    setCheckout(null);
    setReference('');
    setReferenceCode('');
    setReceipt(null);
  }

  async function refreshData() {
    setLoading(true);
    setDetailLoading(true);
    setRefreshKey(key => key + 1);
  }

  async function submitPayment(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!selectedInstallment || selectedLoan?.status !== 'ACTIVO' || !validAmount || busy) return;
    const value = Number(parsedAmount.toFixed(2));
    if (mode === 'TRANSFER') {
      if (!referenceCode.trim()) { notify('Ingresa el código de operación.', true); return; }
      if (!receipt) { notify('Adjunta el comprobante de transferencia.', true); return; }
      if (!RECEIPT_TYPES.includes(receipt.type)) { notify('El comprobante debe ser una imagen JPG, PNG, WEBP o un PDF.', true); return; }
      if (receipt.size > MAX_RECEIPT_SIZE) { notify('El comprobante no puede superar los 5 MB.', true); return; }
    }
    setBusy(true);
    try {
      if (mode === 'MERCADO_PAGO') {
        const result = await api<Checkout>('/mercadopago/checkout', {
          method: 'POST', body: JSON.stringify({ installmentId: selectedInstallment.id, amount: value.toFixed(2), payerEmail: payerEmail.trim() })
        });
        const url = new URL(result.checkoutUrl);
        if (url.protocol !== 'https:') throw new Error('Mercado Pago devolvió una dirección de pago no segura.');
        setCheckout(result);
        return;
      }
      if (mode === 'CASH') {
        await api('/payments', { method: 'POST', body: JSON.stringify({
          installmentId: selectedInstallment.id, amount: value.toFixed(2),
          reference: reference.trim() || null, fullPayment: !partial
        }) });
      } else {
        const form = new FormData();
        form.append('installmentId', String(selectedInstallment.id));
        form.append('amount', value.toFixed(2));
        form.append('referenceCode', referenceCode.trim());
        form.append('receipt', receipt as File);
        await api('/payments', { method: 'POST', body: form });
      }
      notify(mode === 'CASH' ? 'Pago en efectivo registrado.' : 'Transferencia registrada correctamente.');
      setReference('');
      setReferenceCode('');
      setReceipt(null);
      setCheckout(null);
      await refreshData();
    } catch (error) {
      notify(errorMessage(error), true);
    } finally {
      setBusy(false);
    }
  }

  if (me.role !== 'ADVISOR') return <div className="payments-page"><section className="payments-panel">La gestión de pagos está disponible para asesores.</section></div>;

  return (
    <main className="payments-page">
      <section className="payments-heading">
        <div><span className="payments-eyebrow">COBRANZAS · {me.agency}</span><h3>Pagos de préstamos</h3><p>Registra abonos y consulta los movimientos aplicados a cada cuota.</p></div>
        <button type="button" className="payments-button secondary" disabled={loading || detailLoading} onClick={() => void refreshData()}>↻ Actualizar</button>
      </section>

      {loadError && <div className="payments-error" role="alert">{loadError}</div>}
      {loading ? <section className="payments-panel">Cargando préstamos…</section> : loans.length === 0 && !hasLoanSearch ? (
        <section className="payments-empty"><span>▤</span><h4>No hay préstamos activos</h4><p>Cuando haya préstamos vigentes en tu sede, podrás registrar aquí sus pagos.</p></section>
      ) : <>
        <section className="payments-panel payments-loans-panel">
          <div className="payments-section-title"><div><span className="payments-step">00</span><h4>Préstamos registrados</h4></div><small>{me.agency}</small></div>
          <div className="payments-loan-filters">
            <label className="payments-field"><span>Nombre o razón social</span><input value={nameFilter} onChange={event => setNameFilter(event.target.value)} placeholder="Buscar cliente o empresa" /></label>
            <label className="payments-field"><span>DNI o RUC</span><input value={documentFilter} onChange={event => { const value = event.target.value; if (/^\d{0,11}$/.test(value)) setDocumentFilter(value); }} inputMode="numeric" maxLength={11} placeholder="8 u 11 dígitos" /></label>
            <label className="payments-field"><span>Tipo de documento</span><select value={documentTypeFilter} onChange={event => setDocumentTypeFilter(event.target.value)}><option value="TODOS">Todos</option><option value="DNI">DNI</option><option value="RUC10">RUC 10</option><option value="RUC20">RUC 20</option></select></label>
            <button type="button" className="payments-button secondary" onClick={clearLoanFilters}>Limpiar filtros</button>
          </div>
          <div className="payments-alert-legend" aria-label="Leyenda de alertas de cuotas"><span className="overdue">Moroso</span><span className="today">Vence hoy</span><span className="week">Vence esta semana</span><span className="paid">Pagada</span></div>
          <div className="payments-table-wrap"><table className="payments-table payments-loans-table"><thead><tr><th>N.° préstamo</th><th>Cliente</th><th>Documento</th><th>Capital original</th><th>Capital pendiente</th><th>Cuotas</th><th>Estado</th><th>Alerta de cuotas</th><th>Acción</th></tr></thead>
            <tbody>{visibleLoans.length ? visibleLoans.map(loan => <tr key={loan.id} className={`payments-loan-row ${installmentAlertClass(loan)} ${String(loan.id) === selectedLoanId ? 'selected' : ''}`}>
              <td>PR-{String(loan.id).padStart(6, '0')}</td><td>{loan.client}</td><td>{loan.documentType || 'DNI'} · {loan.borrowerDocument || loan.dni}</td><td>{money(loan.principal)}</td><td>{money(loan.outstandingPrincipal)}</td><td>{loan.installments}</td><td>{loan.status}</td><td><span className={`payments-alert-pill ${installmentAlertClass(loan)}`}>{installmentAlertLabel(loan)}</span></td><td><button type="button" className="payments-button secondary" onClick={() => chooseLoan(loan)}>{loan.status === 'ACTIVO' ? 'Pagar' : 'Ver'}</button></td>
            </tr>) : <tr><td colSpan={9} className="payments-table-empty">No hay préstamos que coincidan con los filtros.</td></tr>}</tbody>
          </table></div>
        </section>
        <section className="payments-overview">
          <label className="payments-loan-picker"><span>Préstamo</span><select value={selectedLoanId} onChange={event => { setDetailLoading(true); setInstallments([]); setHistory([]); setInstallmentId(''); setAmount(''); setSelectedLoanId(event.target.value); setCheckout(null); }}>
            {visibleLoans.map(loan => <option key={loan.id} value={loan.id}>N.° {String(loan.id).padStart(6, '0')} · {loan.client}</option>)}
          </select></label>
          <article><span>Capital pendiente</span><strong>{money(selectedLoan?.outstandingPrincipal)}</strong><small>Saldo de capital del préstamo</small></article>
          <article><span>Saldo total del préstamo</span><strong>{money(selectedLoan?.totalOutstanding)}</strong><small>Capital, intereses y cargos pendientes</small></article>
        </section>

        <div className="payments-layout">
          <section className="payments-panel payments-form-panel">
            <div className="payments-section-title"><div><span className="payments-step">01</span><h4>Registrar un pago</h4></div><small>{detailLoading ? 'Actualizando cuotas…' : `${openInstallments.length} cuotas pendientes`}</small></div>
            {selectedLoan && selectedLoan.status !== 'ACTIVO' && <div className="payments-hint">Este préstamo está {selectedLoan.status.toLowerCase()}; solo puedes consultar el cronograma y el historial.</div>}
            <form onSubmit={event => void submitPayment(event)}>
              <label className="payments-field"><span>Cuota</span><select value={installmentId} onChange={event => chooseInstallment(event.target.value)} required disabled={detailLoading || !openInstallments.length}>
                {openInstallments.length ? openInstallments.map(row => <option key={row.id} value={row.id}>Cuota {row.number} · vence {dateLabel(row.dueDate)} · saldo {money(row.outstanding)}</option>) : <option value="">No hay cuotas pendientes</option>}
              </select></label>
              <div className="payments-mode-grid" role="group" aria-label="Método de pago">
                {([{ id: 'CASH', title: 'Efectivo', icon: '▣' }, { id: 'TRANSFER', title: 'Transferencia', icon: '⇄' }, { id: 'MERCADO_PAGO', title: 'Mercado Pago', icon: '◈' }] as const).map(item => <button type="button" key={item.id} className={`payments-mode ${mode === item.id ? 'selected' : ''}`} onClick={() => setPaymentMode(item.id)}><span>{item.icon}</span>{item.title}</button>)}
              </div>
              <fieldset className="payments-amount-options"><legend>Importe del pago</legend>
                <label><input type="radio" name="payment-size" checked={!partial} onChange={() => setPartial(false)} /> Pago completo <small>{money(completeCharge)}</small></label>
                <label><input type="radio" name="payment-size" checked={partial} onChange={() => setPartial(true)} /> Abono parcial</label>
              </fieldset>
              <label className="payments-field">
                <span>Importe (S/)</span>
                <input type="number" inputMode="decimal"
                  min={partial ? (mode === 'CASH' ? '0.10' : '0.01') : '0'}
                  max={balance} step={partial && mode === 'CASH' ? '0.10' : '0.01'}
                  value={partial ? amount : selectedInstallment ? completeCharge.toFixed(2) : ''}
                  onChange={event => setAmount(event.target.value)} readOnly={!partial} required />
                <small>Saldo pendiente de la cuota: {money(balance)}</small>
                {mode === 'CASH' && partial && <small>El abono en efectivo debe ser múltiplo de S/ 0.10.</small>}
              </label>
              {mode === 'CASH' && !partial && cashAdjustment > 0 && (
                <div className="payments-hint">Descuento por redondeo en efectivo: {money(cashAdjustment)}.</div>
              )}

              {mode === 'MERCADO_PAGO' && <label className="payments-field"><span>Correo del cliente</span><input type="email" value={payerEmail} onChange={event => setPayerEmail(event.target.value)} maxLength={128} autoComplete="email" required placeholder="cliente@correo.com" /><small>Mercado Pago lo requiere para abrir el checkout.</small></label>}
              {Number(selectedInstallment?.lateFeeOutstanding ?? 0) > 0 && (
                <div className="payments-hint">El saldo de la cuota incluye {money(selectedInstallment?.lateFeeOutstanding)} de mora.</div>
              )}
              {mode === 'CASH' && <label className="payments-field"><span>Referencia / nota <small>Opcional</small></span><input value={reference} onChange={event => setReference(event.target.value)} maxLength={180} placeholder="Ej. recibo o detalle de caja" /></label>}
              {mode === 'TRANSFER' && <>
                <label className="payments-field"><span>Código de operación</span><input value={referenceCode} onChange={event => setReferenceCode(event.target.value)} maxLength={100} autoComplete="off" required placeholder="Código indicado por el banco" /></label>
                <label className="payments-upload"><input type="file" accept="image/jpeg,image/png,image/webp,application/pdf" onChange={event => setReceipt(event.target.files?.[0] ?? null)} required /><span className="payments-upload-icon">↑</span><strong>{receipt ? receipt.name : 'Adjuntar comprobante'}</strong><small>{receipt ? `${(receipt.size / 1024 / 1024).toFixed(2)} MB · ${receipt.type}` : 'JPG, PNG, WEBP o PDF · máximo 5 MB'}</small></label>
              </>}
              {mode === 'MERCADO_PAGO' && <div className="payments-hint">Se generará un enlace seguro de Mercado Pago. El pago se reflejará en el historial cuando el proveedor confirme la operación.</div>}
              <button className="payments-button primary" type="submit" disabled={busy || detailLoading || selectedLoan?.status !== 'ACTIVO' || !selectedInstallment || !validAmount || (mode === 'MERCADO_PAGO' && !validPayerEmail) || (mode === 'TRANSFER' && (!referenceCode.trim() || !receipt))}>
                {busy ? 'Procesando…' : mode === 'CASH' ? (!partial && completeCharge === 0 && cashAdjustment > 0 ? 'Aplicar ajuste de redondeo' : 'Registrar pago en efectivo') : mode === 'TRANSFER' ? 'Registrar transferencia' : 'Generar QR de pago'}
              </button>
            </form>
            {checkout && <div className="payments-checkout"><div><strong>Escanea para pagar</strong><p>Cuota {selectedInstallment?.number} · {money(checkout.amount)}</p></div><QRCodeSVG value={checkout.checkoutUrl} size={176} level="M" includeMargin /><a href={checkout.checkoutUrl} target="_blank" rel="noreferrer">Abrir Mercado Pago en otra pestaña ↗</a><small>La cuota se actualizará al confirmarse el pago. Usa “Actualizar” para consultar el estado.</small></div>}
          </section>

          <section className="payments-panel payments-installments-panel">
            <div className="payments-section-title"><div><span className="payments-step">02</span><h4>Estado de cuotas</h4></div></div>
            {detailLoading ? <p className="payments-muted">Cargando cronograma…</p> : <div className="payments-installments">
              {installments.map(row => <button type="button" key={row.id} className={`payments-installment ${String(row.id) === installmentId ? 'active' : ''} ${Number(row.outstanding) <= 0 ? 'paid' : ''}`} disabled={Number(row.outstanding) <= 0} onClick={() => chooseInstallment(String(row.id))}>
                <span className="payments-installment-number">{Number(row.outstanding) <= 0 ? '✓' : String(row.number).padStart(2, '0')}</span><span className="payments-installment-info"><strong>Cuota {row.number}</strong><small>Vence {dateLabel(row.dueDate)}</small></span><span className="payments-installment-balance"><strong>{money(row.outstanding)}</strong><small>{Number(row.outstanding) <= 0 ? 'Pagada' : row.status}</small></span>
              </button>)}
            </div>}
          </section>
        </div>

        <section className="payments-panel payments-history-panel">
          <div className="payments-section-title"><div><span className="payments-step">03</span><h4>Historial de pagos</h4></div><span className="payments-history-count">{history.length} registros</span></div>
          <div className="payments-table-wrap"><table className="payments-table"><thead><tr><th>Fecha</th><th>Cuota</th><th>Método</th><th>Importe</th><th>Referencia</th><th>Estado</th><th>Comprobante</th></tr></thead>
            <tbody>{history.length ? history.map(payment => <tr key={payment.id}><td>{dateLabel(payment.paidAt)}</td><td>{payment.installmentNumber ? `Cuota ${payment.installmentNumber}` : `#${payment.installmentId}`}</td><td>{modeLabel(payment.method)}</td><td><strong>{money(payment.amount)}</strong></td><td>{payment.reference || '—'}</td><td><span className="payments-status">{payment.status}</span></td><td>{payment.receipt?.startsWith('http') ? <a href={payment.receipt} target="_blank" rel="noreferrer">Ver adjunto ↗</a> : payment.receipt ? <span title={payment.receipt}>Adjunto guardado</span> : null}<button type="button" className="payments-receipt-button" disabled={!selectedLoan} onClick={() => selectedLoan && setReceiptInfo({ payment, loan: selectedLoan })}>Imprimir constancia</button></td></tr>) : <tr><td colSpan={7} className="payments-table-empty">Aún no hay pagos registrados para este préstamo.</td></tr>}</tbody>
          </table></div>
        </section>
        {receiptInfo && <div className="payment-print-overlay" role="dialog" aria-modal="true" aria-label="Constancia interna de pago">
          <article className="payment-print-receipt">
            <header><strong>PRÉSTAMO CASTILLO</strong><span>{receiptInfo.loan.agency}</span></header>
            <p className="payment-print-kicker">COBRANZAS</p><h1>Constancia interna de pago</h1>
            
            <dl>
              <div><dt>N.° de constancia</dt><dd>CP-{String(receiptInfo.payment.id).padStart(8, '0')}</dd></div>
              <div><dt>Fecha de pago</dt><dd>{dateLabel(receiptInfo.payment.paidAt)}</dd></div>
              <div><dt>Cliente</dt><dd>{receiptInfo.loan.client}</dd></div>
              <div><dt>Documento</dt><dd>{receiptInfo.loan.documentType || 'DNI'} · {receiptInfo.loan.borrowerDocument || receiptInfo.loan.dni}</dd></div>
              <div><dt>Préstamo</dt><dd>PR-{String(receiptInfo.loan.id).padStart(6, '0')}</dd></div>
              <div><dt>Cuota</dt><dd>{receiptInfo.payment.installmentNumber ?? `#${receiptInfo.payment.installmentId}`}</dd></div>
              <div><dt>Medio de pago</dt><dd>{modeLabel(receiptInfo.payment.method)}</dd></div>
              <div><dt>Referencia</dt><dd>{receiptInfo.payment.reference || '—'}</dd></div>
              <div className="payment-print-total"><dt>Importe recibido</dt><dd>{money(receiptInfo.payment.amount)}</dd></div>
              {Number(receiptInfo.payment.cashRoundingAdjustment ?? 0) > 0 && (
                <div><dt>Descuento por redondeo</dt><dd>{money(receiptInfo.payment.cashRoundingAdjustment)}</dd></div>
              )}
              <div><dt>Saldo actual del préstamo</dt><dd>{money(receiptInfo.loan.totalOutstanding)}</dd></div>
              <div><dt>Estado</dt><dd>{receiptInfo.payment.status}</dd></div>
            </dl>
            <p className="payment-print-footnote">Guarde esta constancia como respaldo del registro interno. Para efectos tributarios, la empresa debe emitir el comprobante electrónico que corresponda.</p>
            <button type="button" className="payments-button secondary payment-print-actions" onClick={() => setReceiptInfo(null)}>Cerrar</button>
          </article>
        </div>}
      </>}
    </main>
  );
}
