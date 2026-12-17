import { useEffect, useMemo, useState, type FormEvent } from 'react';
import { isJudicialInstallment } from '../utils/judicialStatus';
import { api, money } from '../api/api';
import type { Installment, Loan, Me } from '../types/models';
import './Pagos.css';
import { createPortal } from 'react-dom';
import { QRCodeSVG } from 'qrcode.react';

const transferDetails = {
  bank: import.meta.env.VITE_TRANSFER_BANK || 'Banco',
  account: import.meta.env.VITE_TRANSFER_ACCOUNT || '',
  cci: import.meta.env.VITE_TRANSFER_CCI || '',
  holder: import.meta.env.VITE_TRANSFER_HOLDER || '',
};

type PaymentMode = 'CASH' | 'TRANSFER' | 'MERCADO_PAGO' | 'YAPE';
type Checkout = {
  orderId: number;
  loanId: number;
  installmentId: number;
  amount: number;
  status: string;
  checkoutUrl: string;
};
type CheckoutStatus = {
  orderId: number;
  status: string;
  paid: boolean;
  amount: number;
  message: string;
};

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

  principalAmount?: number | null;
  interestAmount?: number | null;
  insuranceAmount?: number | null;
  lateFeeAmount?: number | null;
};
type YapePaymentResult = {
  orderId: number;
  loanId: number;
  installmentId: number;
  amount: number;
  status: string;
  approved: boolean;
  message: string;
};

type OrderStatus = {
  orderId: number | null;
  status: string;
  paid: boolean;
  amount: number | null;
  message: string;
};

type MercadoPagoYapeInstance = {
  yape: (options: { otp: string; phoneNumber: string }) => {
    create: () => Promise<{ id: string }>;
  };
};

declare global {
  interface Window {
    MercadoPago?: new (
      publicKey: string,
      options?: { locale?: string }
    ) => MercadoPagoYapeInstance;
  }
}

const MAX_RECEIPT_SIZE = 5 * 1024 * 1024;
const RECEIPT_TYPES = ['application/pdf', 'image/jpeg', 'image/png', 'image/webp'];

function errorMessage(error: unknown) {
  return error instanceof Error ? error.message : 'No se pudo completar la operación.';
}

function isLoanPayableStatus(status: string) {
  return !['JUDICIAL', 'FINALIZADO', 'PAGADO', 'PAGADA', 'CANCELADO', 'CERRADO'].includes(
    String(status || '').toUpperCase()
  );
}

function dateLabel(value?: string | null) {
  if (!value) return '—';
  const date = new Date(`${value.slice(0, 10)}T00:00:00`);
  return Number.isNaN(date.getTime()) ? value : date.toLocaleDateString('es-PE', { dateStyle: 'medium' });
}

function todayInLimaIso() {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'America/Lima',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit'
  }).formatToParts(new Date());
  const part = (type: string) => parts.find(item => item.type === type)?.value ?? '';
  return `${part('year')}-${part('month')}-${part('day')}`;
}

type InstallmentVisualState = 'judicial' | 'overdue' | 'today' | 'week' | 'paid' | 'upcoming';

function installmentVisualState(row: Installment, judicial = false): InstallmentVisualState {
  if (row.status === 'PAGADA' || Number(row.outstanding) <= 0) return 'paid';

  if (judicial || isJudicialInstallment(row)) return 'judicial';
  const dueDate = String(row.dueDate ?? '').slice(0, 10);
  if (!/^\d{4}-\d{2}-\d{2}$/.test(dueDate)) return 'upcoming';

  const today = todayInLimaIso();
  if (dueDate < today) return 'overdue';
  if (dueDate === today) return 'today';

  const [year, month, day] = today.split('-').map(Number);
  const current = new Date(Date.UTC(year, month - 1, day));
  const dayOfWeek = current.getUTCDay();
  const daysUntilSunday = dayOfWeek === 0 ? 0 : 7 - dayOfWeek;
  current.setUTCDate(current.getUTCDate() + daysUntilSunday);
  const weekEnd = [
    current.getUTCFullYear(),
    String(current.getUTCMonth() + 1).padStart(2, '0'),
    String(current.getUTCDate()).padStart(2, '0')
  ].join('-');

  return dueDate <= weekEnd ? 'week' : 'upcoming';
}

function installmentVisualLabel(state: InstallmentVisualState) {
  if (state === 'judicial') return 'Judicial';
  if (state === 'overdue') return 'Morosa';
  if (state === 'today') return 'Vence hoy';
  if (state === 'week') return 'Esta semana';
  if (state === 'paid') return 'Pagada';
  return 'Vigente';
}

function installmentOverdueDays(row: Installment) {
  const dueDate = String(row.dueDate ?? '').slice(0, 10);
  const today = todayInLimaIso();
  if (!['overdue', 'judicial'].includes(installmentVisualState(row))) return 0;
  const due = Date.parse(`${dueDate}T00:00:00Z`);
  const now = Date.parse(`${today}T00:00:00Z`);
  return Math.max(0, Math.round((now - due) / 86400000));
}

function installmentLateFee(row: Installment) {
  return Math.max(0, Number(row.lateFeeOutstanding ?? 0));
}

function installmentBaseBalance(row: Installment) {
  return Math.max(0, Number(row.outstanding ?? 0) - installmentLateFee(row));
}

function modeLabel(value: string) {
  if (value === 'CASH' || value === 'EFECTIVO') return 'Efectivo';
  if (value === 'TRANSFER' || value === 'TRANSFERENCIA') return 'Transferencia';
  if (value === 'YAPE') return 'Yape';
  return value || '—';
}

function checkoutStatusLabel(status?: string) {
  switch ((status || '').toUpperCase()) {
    case 'PAID': return 'Pago confirmado';
    case 'PROCESSING': return 'Pago en procesamiento';
    case 'FAILED': return 'Pago rechazado';
    case 'CANCELED': return 'Orden cancelada';
    case 'EXPIRED': return 'QR vencido';
    case 'CREATING': return 'Preparando el cobro';
    default: return 'Esperando confirmación';
  }
}

function checkoutStatusIsTerminal(status?: string) {
  return ['FAILED', 'CANCELED', 'EXPIRED'].includes((status || '').toUpperCase());
}

function installmentAlertLabel(loan: Loan) {
  if (loan.status === 'JUDICIAL') return 'Judicial';
  if (loan.status === 'PAGADO' || loan.status === 'PAGADA' || loan.installmentAlert === 'PAGADA') return 'Pagada';
  if (loan.installmentAlert === 'MOROSO' || loan.hasOverdueInstallments) return 'Moroso';
  if (loan.installmentAlert === 'VENCE_HOY' || loan.hasDueToday) return 'Vence hoy';
  if (loan.installmentAlert === 'VENCE_SEMANA' || loan.hasDueThisWeek) return 'Vence esta semana';
  return '—';
}

function installmentAlertClass(loan: Loan) {
  const alert = installmentAlertLabel(loan);
  if (alert === 'Judicial') return 'judicial';
  if (alert === 'Pagada') return 'paid';
  if (alert === 'Moroso') return 'overdue';
  if (alert === 'Vence hoy') return 'today';
  if (alert === 'Vence esta semana') return 'week';
  return 'normal';
}

type PagosProps = {
  me: Me;
  notify: (message: string, error?: boolean) => void;
  initialLoan?: Loan;
  initialInstallmentId?: number;
  onBack?: () => void;
};

function amountToWords(amount: number): string {
  const units = [
    'CERO', 'UNO', 'DOS', 'TRES', 'CUATRO',
    'CINCO', 'SEIS', 'SIETE', 'OCHO', 'NUEVE',
    'DIEZ', 'ONCE', 'DOCE', 'TRECE', 'CATORCE',
    'QUINCE', 'DIECISÉIS', 'DIECISIETE',
    'DIECIOCHO', 'DIECINUEVE', 'VEINTE',
    'VEINTIUNO', 'VEINTIDÓS', 'VEINTITRÉS',
    'VEINTICUATRO', 'VEINTICINCO', 'VEINTISÉIS',
    'VEINTISIETE', 'VEINTIOCHO', 'VEINTINUEVE'
  ];

  const tens = [
    '', '', 'VEINTE', 'TREINTA', 'CUARENTA',
    'CINCUENTA', 'SESENTA', 'SETENTA',
    'OCHENTA', 'NOVENTA'
  ];

  const hundreds = [
    '', 'CIENTO', 'DOSCIENTOS', 'TRESCIENTOS',
    'CUATROCIENTOS', 'QUINIENTOS', 'SEISCIENTOS',
    'SETECIENTOS', 'OCHOCIENTOS', 'NOVECIENTOS'
  ];

  function apocopate(text: string): string {
    return text
      .replace(/VEINTIUNO$/, 'VEINTIÚN')
      .replace(/UNO$/, 'UN');
  }

  function convert(n: number): string {
    if (n < 30) return units[n];

    if (n < 100) {
      return tens[Math.floor(n / 10)]
        + (n % 10 ? ' Y ' + convert(n % 10) : '');
    }

    if (n === 100) return 'CIEN';

    if (n < 1000) {
      return hundreds[Math.floor(n / 100)]
        + (n % 100 ? ' ' + convert(n % 100) : '');
    }

    if (n < 1000000) {
      const thousands = Math.floor(n / 1000);

      return (thousands === 1
        ? 'MIL'
        : apocopate(convert(thousands)) + ' MIL')
        + (n % 1000 ? ' ' + convert(n % 1000) : '');
    }

    const millions = Math.floor(n / 1000000);

    return (millions === 1
      ? 'UN MILLÓN'
      : apocopate(convert(millions)) + ' MILLONES')
      + (n % 1000000 ? ' '
        + convert(n % 1000000) : '');
  }

  if (!Number.isFinite(amount) || amount < 0) {
    return 'IMPORTE NO DISPONIBLE';
  }

  const cents = Math.round(amount * 100);
  const integer = Math.floor(cents / 100);
  const decimal = String(cents % 100).padStart(2, '0');

  return `${apocopate(convert(integer))} Y ${decimal}/100 SOLES`;
}

function ComprobantePago({
  payment,
  loan,
  onClose
}: {
  payment: PaymentHistory;
  loan: Loan;
  onClose: () => void;
}) {
  const tipoDocumento = String(
    loan.documentType ?? 'DNI'
).trim().toUpperCase();

const isFactura = [
    'RUC',
    'RUC10',
    'RUC20'
].includes(tipoDocumento);

const tituloComprobante = isFactura
    ? 'FACTURA'
    : 'BOLETA DE VENTA';

const numeroComprobante =
    `${isFactura ? 'F001' : 'B001'}-${String(payment.id).padStart(8, '0')}`;

const nombreReceptor = isFactura
    ? loan.companyName || loan.client
    : loan.client;

const documentoReceptor =
    loan.borrowerDocument || loan.dni;

  const documentTitle = isFactura
    ? 'FACTURA'
    : 'BOLETA DE VENTA';

  const correlativo =
    String(payment.id).padStart(8, '0');

  const amount = Number(payment.amount);

  const discount =
    Number(payment.cashRoundingAdjustment ?? 0);

  const subtotal = amount + discount;

  const allocationAvailable = [
    payment.principalAmount,
    payment.interestAmount,
    payment.insuranceAmount,
    payment.lateFeeAmount
  ].every(value => value != null);

  const details = allocationAvailable
    ? [
        {
          description: 'Amortización de capital',
          amount: Number(payment.principalAmount)
        },
        {
          description: 'Intereses',
          amount: Number(payment.interestAmount)
        },
        {
          description: 'Seguro',
          amount: Number(payment.insuranceAmount)
        },
        {
          description: 'Mora',
          amount: Number(payment.lateFeeAmount)
        }
      ].filter(item => item.amount > 0)
    : [
        {
          description: `Pago de cuota N.º ${
            payment.installmentNumber
              ?? payment.installmentId
          }`,
          amount: subtotal
        }
      ];

  const issuerName =
    import.meta.env.VITE_EMISOR_RAZON_SOCIAL
    || 'PRÉSTAMOS CASTILLO';

  const aCentimos = (valor: unknown) =>
    Math.round(Number(valor ?? 0) * 100);

const capitalCentimos = aCentimos(payment.principalAmount);
const interesCentimos = aCentimos(payment.interestAmount);
const seguroCentimos = aCentimos(payment.insuranceAmount);
const moraCentimos = aCentimos(payment.lateFeeAmount);

const descuentoCentimos = aCentimos(
    payment.cashRoundingAdjustment
);

const importePagadoCentimos = aCentimos(payment.amount);

const desgloseDisponible =
    [
        payment.principalAmount,
        payment.interestAmount,
        payment.insuranceAmount,
        payment.lateFeeAmount
    ].every(valor => valor != null) &&
    capitalCentimos +
        interesCentimos +
        seguroCentimos +
        moraCentimos ===
        importePagadoCentimos + descuentoCentimos;

// Tasa utilizada para la simulación tributaria
const tasaIgv = 0.18;

// El interés incluye el IGV
const valorGravadoCentimos = Math.round(
    interesCentimos / (1 + tasaIgv)
);

const igvCentimos =
    interesCentimos - valorGravadoCentimos;

// Capital fuera de la base del IGV
const valorInafectoCentimos = capitalCentimos;

const otrosCargosCentimos =
    seguroCentimos + moraCentimos;

const subtotalCentimos =
    valorGravadoCentimos + valorInafectoCentimos;

const formatoTributario = (centimos: number) =>
    desgloseDisponible
        ? money(centimos / 100)
        : '—';

  return (
    <div
      className="payment-print-overlay"
      role="dialog"
      aria-modal="true"
      aria-label={documentTitle}
    >
      <article className="payment-print-receipt sunat-receipt">

        <header className="sunat-header">
          <div className="sunat-emitter">
            <h2>{issuerName}</h2>
            <p>Sucursal: {loan.agency}</p>
            <p>PERÚ</p>
          </div>

          <div className={`sunat-document-box ${
    isFactura ? 'sunat-factura' : 'sunat-boleta'
}`}>
    <strong>{tituloComprobante}</strong>
    <span>{numeroComprobante}</span>
</div>
        </header>

        <div className="sunat-client-data">
          <p>
            <strong>Fecha de emisión:</strong>
            {dateLabel(payment.paidAt)}
          </p>

          <div>
    <strong>
        {isFactura ? 'Razón social:' : 'Señor(es):'}
    </strong>
    <span>{nombreReceptor}</span>
</div>

<div>
    <strong>
        {isFactura ? 'RUC:' : 'DNI:'}
    </strong>
    <span>{documentoReceptor}</span>
</div>

          <p>
            <strong>Tipo de moneda:</strong>
            SOLES
          </p>

          <p>
            <strong>Medio de pago:</strong>
            {modeLabel(payment.method)}
          </p>

          <p>
            <strong>Referencia:</strong>
            {payment.reference || '—'}
          </p>

          <p>
            <strong>Observación:</strong>
            Préstamo PR-{String(loan.id).padStart(6, '0')}
            {' · '}
            Cuota N.º {payment.installmentNumber
              ?? payment.installmentId}
          </p>
        </div>

        <table className="sunat-items">
          <thead>
            <tr>
              <th>Cant.</th>
              <th>Unidad</th>
              <th>Descripción</th>
              <th>Valor unitario</th>
              <th>Importe</th>
            </tr>
          </thead>

          <tbody>
            {details.map(item => (
              <tr key={item.description}>
                <td>1.00</td>
                <td>UNIDAD</td>
                <td>{item.description}</td>
                <td>{money(item.amount)}</td>
                <td>{money(item.amount)}</td>
              </tr>
            ))}
          </tbody>
        </table>

        <div className="sunat-bottom">
          <div className="sunat-words">
            <strong>SON: {amountToWords(amount)}</strong>

            <p>Estado: {payment.status}</p>

            <p>
              Constancia interna:
              {' '}CP-{correlativo}
            </p>
          </div>

          <div className="sunat-totals">
    <table className="sunat-tax-table">
        <tbody>
            <tr>
                <td>Sub Total Ventas:</td>
                <td>{formatoTributario(subtotalCentimos)}</td>
            </tr>

            <tr>
                <td>Anticipos:</td>
                <td>{money(0)}</td>
            </tr>

            <tr>
                <td>Descuentos (redondeo):</td>
                <td>{money(descuentoCentimos / 100)}</td>
            </tr>

            <tr>
                <td>Valor Venta (Op. Gravada):</td>
                <td>{formatoTributario(valorGravadoCentimos)}</td>
            </tr>

            <tr>
                <td>Op. Inafecta:</td>
                <td>{formatoTributario(valorInafectoCentimos)}</td>
            </tr>

            <tr>
                <td>Op. Exonerada:</td>
                <td>{money(0)}</td>
            </tr>

            <tr>
                <td>ISC:</td>
                <td>{money(0)}</td>
            </tr>

            <tr>
                <td>IGV (18 %):</td>
                <td>{formatoTributario(igvCentimos)}</td>
            </tr>

            <tr>
                <td>Otros cargos:</td>
                <td>{formatoTributario(otrosCargosCentimos)}</td>
            </tr>

            <tr className="sunat-tax-total">
                <td>Importe Total:</td>
                <td>{money(payment.amount)}</td>
            </tr>
        </tbody>
    </table>
</div>
        </div>
        <div className="sunat-actions payment-print-actions">
          <button
            type="button"
            className="payments-button secondary"
            onClick={onClose}
          >
            Cerrar
          </button>

          <button
            type="button"
            className="payments-button primary"
            onClick={() => window.print()}
          >
            Imprimir / Guardar PDF
          </button>
        </div>

      </article>
    </div>
  );
}

export function Pagos({
  me,
  notify,
  initialLoan,
  initialInstallmentId,
  onBack
}: PagosProps) {
  const embedded = Boolean(initialLoan && initialInstallmentId != null && onBack);
  const [loans, setLoans] = useState<Loan[]>(initialLoan ? [initialLoan] : []);
  const [selectedLoanId, setSelectedLoanId] = useState(initialLoan ? String(initialLoan.id) : '');
  const [nameFilter, setNameFilter] = useState('');
  const [documentFilter, setDocumentFilter] = useState('');
  const [documentTypeFilter, setDocumentTypeFilter] = useState('TODOS');
  const [includePaidLoans, setIncludePaidLoans] = useState(false);
  const [historyError, setHistoryError] = useState('');
  const [installments, setInstallments] = useState<Installment[]>([]);
  const [history, setHistory] = useState<PaymentHistory[]>([]);
  const [installmentId, setInstallmentId] = useState(initialInstallmentId != null ? String(initialInstallmentId) : '');
  const [mode, setMode] = useState<PaymentMode>('CASH');
  const [partial, setPartial] = useState(false);
  const [amount, setAmount] = useState('');
  const [payerEmail, setPayerEmail] = useState('');
  const [checkout, setCheckout] = useState<Checkout | null>(null);
  const [checkoutStatus, setCheckoutStatus] = useState<CheckoutStatus | null>(null);
  const [checkoutError, setCheckoutError] = useState('');
  const [yapePhone, setYapePhone] = useState('');
  const [yapeOtp, setYapeOtp] = useState('');
  const [yapeResult, setYapeResult] = useState<YapePaymentResult | null>(null);
  const [reference, setReference] = useState('');
  const [referenceCode, setReferenceCode] = useState('');
  const [receipt, setReceipt] = useState<File | null>(null);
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
      : loans.filter(loan => (includePaidLoans && ['PAGADO', 'PAGADA', 'FINALIZADO', 'CERRADO'].includes(loan.status))
          || String(loan.id) === selectedLoanId
          || (isLoanPayableStatus(loan.status) && (loan.hasCurrentMonthInstallments || loan.hasOverdueInstallments)));
    const name = nameFilter.trim().toLocaleLowerCase('es-PE');
    const document = documentFilter.replace(/\D/g, '');
    return candidates.filter(loan => {
      const matchesName = !name || loan.client.toLocaleLowerCase('es-PE').includes(name);
      const loanDocument = String(loan.borrowerDocument || loan.dni || '');
      const matchesDocument = !document || loanDocument.includes(document) || String(loan.responsibleDni || '').includes(document);
      const matchesType = documentTypeFilter === 'TODOS' || loan.documentType === documentTypeFilter;
      return matchesName && matchesDocument && matchesType;
    });
  }, [loans, hasLoanSearch, nameFilter, documentFilter, documentTypeFilter, includePaidLoans, selectedLoanId]);

  const judicialLoan = (loans.find(loan => String(loan.id) === selectedLoanId) ?? initialLoan)?.status === 'JUDICIAL';
  const installmentLegendItems = useMemo(() => {
    const presentStates = new Set(installments.map(row => installmentVisualState(row, judicialLoan)));
    return [
      { state: 'judicial' as const, className: 'judicial', label: 'Judicial' },
      { state: 'overdue' as const, className: 'overdue', label: 'Moroso' },
      { state: 'today' as const, className: 'today', label: 'Vence hoy' },
      { state: 'week' as const, className: 'week', label: 'Esta semana' },
      { state: 'paid' as const, className: 'paid', label: 'Pagada' },
      { state: 'upcoming' as const, className: 'upcoming', label: 'Vigente' }
    ].filter(item => presentStates.has(item.state));
  }, [installments, judicialLoan]);

  useEffect(() => {
    let current = true;
    api<Loan[]>('/loans')
      .then(data => {
        if (!current) return;
        const initialLoans = data.filter(loan => isLoanPayableStatus(loan.status) && (loan.hasCurrentMonthInstallments || loan.hasOverdueInstallments));
        setLoans(data);
        if (embedded && initialLoan) {
          // En el flujo integrado no se vuelve a elegir el préstamo:
          // se conserva el que se abrió desde el cronograma.
          setSelectedLoanId(String(initialLoan.id));
          // El cronograma ya se solicita al montar el componente. No volver a
          // activar detailLoading aquí: /loans puede responder después de que
          // /schedule ya terminó y dejar la pantalla bloqueada indefinidamente.
        } else {
          setSelectedLoanId(previous => data.some(loan => String(loan.id) === previous)
            ? previous : String(initialLoans[0]?.id ?? ''));
          setDetailLoading(Boolean(data.length && (initialLoans.length || selectedLoanId)));
          if (!data.length || (!initialLoans.length && !selectedLoanId)) {
            setInstallments([]);
            setHistory([]);
            setInstallmentId('');
            setDetailLoading(false);
          }
        }
        setLoadError('');
      })
      .catch(error => { if (current) setLoadError(errorMessage(error)); })
      .finally(() => { if (current) setLoading(false); });
    return () => { current = false; };
  }, [refreshKey, embedded, initialLoan?.id]);

  useEffect(() => {
    if (embedded) return;
    if (visibleLoans.some(loan => String(loan.id) === selectedLoanId)) return;
    if (!visibleLoans.length) {
      if (selectedLoanId) {
        setSelectedLoanId('');
        setInstallments([]);
        setHistory([]);
        setInstallmentId('');
        setAmount('');
        setCheckout(null);
    setCheckoutStatus(null);
    setCheckoutError('');
    setYapeResult(null);
        setYapeOtp('');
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
    setCheckoutStatus(null);
    setCheckoutError('');
    setYapeResult(null);
        setYapeOtp('');
  }, [visibleLoans, selectedLoanId, embedded]);

  useEffect(() => {
    if (!checkout?.orderId || checkoutStatus?.paid || checkoutStatusIsTerminal(checkoutStatus?.status)) return;

    let active = true;
    let timeoutId: number | undefined;

    const checkOrderStatus = async () => {
      try {
        const result = await api<CheckoutStatus>(`/mercadopago/orders/${checkout.orderId}/status`);
        if (!active) return;
        setCheckoutStatus(result);
        setCheckoutError('');

        if (result.paid || result.status === 'PAID') {
          notify('Pago confirmado por Mercado Pago. La cuota fue actualizada.', false);
          setLoading(true);
          setDetailLoading(true);
          setRefreshKey(key => key + 1);
          return;
        }

        if (checkoutStatusIsTerminal(result.status)) {
          setCheckoutError(result.message || 'La orden terminó sin confirmación de pago.');
          return;
        }
      } catch (error) {
        if (active) setCheckoutError(`${errorMessage(error)} Se volverá a consultar automáticamente.`);
      }

      if (active) timeoutId = window.setTimeout(checkOrderStatus, 3000);
    };

    void checkOrderStatus();
    return () => {
      active = false;
      if (timeoutId !== undefined) window.clearTimeout(timeoutId);
    };
  }, [checkout?.orderId, checkoutStatus?.paid, checkoutStatus?.status, notify]);

  useEffect(() => {
    if (!selectedLoanId) return;
    let current = true;
    const scheduleController = new AbortController();
    const historyController = new AbortController();
    const scheduleTimeout = window.setTimeout(() => scheduleController.abort(), 20000);
    const historyTimeout = window.setTimeout(() => historyController.abort(), 20000);

    // El cronograma y el historial son independientes: un fallo o demora del
    // historial no debe dejar bloqueada la tabla de cuotas.
    api<Installment[]>(`/loans/${selectedLoanId}/schedule`, { signal: scheduleController.signal })
      .then(schedule => {
        if (!current) return;
        setInstallments(schedule);
        const selectedFromSchedule = embedded && initialInstallmentId != null
          ? schedule.find(row => String(row.id) === String(initialInstallmentId))
          : undefined;
        const firstPending = [...schedule]
          .filter(row => Number(row.outstanding) > 0)
          .sort((a, b) => a.number - b.number)[0];
        const requestedInstallment = embedded ? selectedFromSchedule : firstPending;
        const nextInstallment = requestedInstallment && firstPending
          && requestedInstallment.number > firstPending.number
            ? firstPending
            : requestedInstallment;
        const nextInstallmentId = String(nextInstallment?.id ?? '');
        const priorityMessage = embedded && requestedInstallment && nextInstallment !== requestedInstallment
          ? `Prioridad de pago: primero debes cancelar completamente la cuota ${firstPending.number}.`
          : '';
        setInstallmentId(nextInstallmentId);
        setAmount(nextInstallment && Number(nextInstallment.outstanding) > 0
          ? Number(nextInstallment.outstanding).toFixed(2)
          : '');
        setPartial(false);
        setLoadError(priorityMessage || (embedded && !selectedFromSchedule
          ? 'No se encontró la cuota seleccionada en el cronograma actualizado.'
          : ''));
      })
      .catch(error => {
        if (current) {
          setInstallments([]);
          setLoadError(scheduleController.signal.aborted
            ? 'El servidor tardó demasiado en cargar el cronograma. Verifica que el backend esté activo e inténtalo nuevamente.'
            : errorMessage(error));
        }
      })
      .finally(() => {
        window.clearTimeout(scheduleTimeout);
        if (current) setDetailLoading(false);
      });

    setHistoryError('');
    api<PaymentHistory[]>(`/loans/${selectedLoanId}/payments`, { signal: historyController.signal })
      .then(payments => { if (current) setHistory(payments); })
      .catch(error => {
        if (current) setHistoryError(errorMessage(error));
      })
      .finally(() => window.clearTimeout(historyTimeout));

    return () => {
      current = false;
      scheduleController.abort();
      historyController.abort();
      window.clearTimeout(scheduleTimeout);
      window.clearTimeout(historyTimeout);
    };
  }, [selectedLoanId, refreshKey, embedded, initialInstallmentId]);

  const selectedLoan = loans.find(loan => String(loan.id) === selectedLoanId) ?? initialLoan;
  const openInstallments = useMemo(() => installments.filter(row => Number(row.outstanding) > 0), [installments]);
  const selectedInstallment = installments.find(row => String(row.id) === installmentId);
  const firstPendingInstallment = useMemo(
    () => [...installments]
      .filter(row => Number(row.outstanding) > 0)
      .sort((a, b) => a.number - b.number)[0],
    [installments]
  );
  const balance = Number(selectedInstallment?.outstanding ?? 0);
  const cashPayoff = Number(selectedInstallment?.cashPayoff ?? balance);
  const parsedAmount = partial ? Number(amount) : balance;
  const validAmount = Number.isFinite(parsedAmount) && parsedAmount > 0 && Math.abs(parsedAmount * 100 - Math.round(parsedAmount * 100)) < 0.000001 && parsedAmount <= balance + 0.000001
    && (mode !== 'CASH' || !partial || Math.round(parsedAmount * 100) % 10 === 0);
  const validPayerEmail = /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(payerEmail.trim());
  const validYapePhone = /^\d{9}$/.test(yapePhone.replace(/\D/g, ''));
  const validYapeOtp = /^\d{6}$/.test(yapeOtp);
  const paidInstallmentsCount = installments.filter(row =>
    row.status === 'PAGADA' || Number(row.outstanding) <= 0
  ).length;
  const scheduleBalanceTotal = installments.reduce(
    (total, row) => total + Math.max(0, Number(row.outstanding ?? 0)),
    0
  );

  function chooseInstallment(value: string) {
    const requested = installments.find(row => String(row.id) === value);
    if (requested && firstPendingInstallment && requested.number > firstPendingInstallment.number) {
      notify(`Prioridad de pago: primero debes cancelar completamente la cuota ${firstPendingInstallment.number}.`, true);
      setInstallmentId(String(firstPendingInstallment.id));
      setAmount(Number(firstPendingInstallment.outstanding).toFixed(2));
      setPartial(false);
      setCheckout(null);
    setCheckoutStatus(null);
    setCheckoutError('');
    setYapeResult(null);
        setYapeOtp('');


      return;
    }
    setInstallmentId(value);
    setAmount(requested ? Number(requested.outstanding).toFixed(2) : '');
    setPartial(false);
    setCheckout(null);
    setCheckoutStatus(null);
    setCheckoutError('');
    setYapeResult(null);
        setYapeOtp('');


  }

  function chooseLoan(loan: Loan) {
    setDetailLoading(true);
    setInstallments([]);
    setHistory([]);
    setInstallmentId('');
    setAmount('');
    setCheckout(null);
    setCheckoutStatus(null);
    setCheckoutError('');
    setYapeResult(null);
        setYapeOtp('');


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
    setCheckoutStatus(null);
    setCheckoutError('');
    setYapeResult(null);
        setYapeOtp('');


    setReference('');
    setReferenceCode('');
    setReceipt(null);
  }

  async function refreshData() {
    setLoading(true);
    setDetailLoading(true);
    setRefreshKey(key => key + 1);
  }

  async function checkYapeStatus() {
    if (!yapeResult || busy) return;
    setBusy(true);
    try {
      const status = await api<OrderStatus>(`/mercadopago/orders/${yapeResult.orderId}/status`);
      setYapeResult(previous => previous ? {
        ...previous,
        status: status.status,
        approved: status.paid,
        message: status.message
      } : previous);
      if (status.paid) {
        notify('Yape confirmó el pago. La cuota fue actualizada.', false);
        await refreshData();
      } else {
        notify(status.message, status.status === 'FAILED');
      }
    } catch (error) {
      notify(errorMessage(error), true);
    } finally {
      setBusy(false);
    }
  }

  async function reconcilePreviousOrder() {
    if (!selectedInstallment || busy) return;
    setBusy(true);
    try {
      const status = await api<OrderStatus>(
        `/mercadopago/installments/${selectedInstallment.id}/reconcile`,
        { method: 'POST' }
      );

      if (status.orderId != null) {
        setYapeResult({
          orderId: status.orderId,
          loanId: selectedLoan?.id ?? initialLoan?.id ?? 0,
          installmentId: selectedInstallment.id,
          amount: status.amount ?? balance,
          status: status.status,
          approved: status.paid,
          message: status.message
        });
      } else {
        setCheckout(null);
    setCheckoutStatus(null);
    setCheckoutError('');
    setYapeResult(null);
      }

      notify(
        status.message,
        ['CREATING', 'PROCESSING'].includes(status.status.toUpperCase())
      );

      if (status.paid || ['FAILED', 'CANCELED', 'EXPIRED'].includes(status.status.toUpperCase())) {
        await refreshData();
      }
    } catch (error) {
      notify(errorMessage(error), true);
    } finally {
      setBusy(false);
    }
  }

  async function submitPayment(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!selectedInstallment || !validAmount || busy) return;
    if (firstPendingInstallment && selectedInstallment.number > firstPendingInstallment.number) {
      notify(`Prioridad de pago: primero debes cancelar completamente la cuota ${firstPendingInstallment.number}.`, true);
      chooseInstallment(String(firstPendingInstallment.id));
      return;
    }

    const value = Number(parsedAmount.toFixed(2));
    if (mode === 'TRANSFER') {
      if (!referenceCode.trim()) { notify('Ingresa el código de operación.', true); return; }
      if (!receipt) { notify('Adjunta el comprobante de transferencia.', true); return; }
      if (!RECEIPT_TYPES.includes(receipt.type)) { notify('El comprobante debe ser una imagen JPG, PNG, WEBP o un PDF.', true); return; }
      if (receipt.size > MAX_RECEIPT_SIZE) { notify('El comprobante no puede superar los 5 MB.', true); return; }
    }
    if (mode === 'MERCADO_PAGO' && !validPayerEmail) { notify('Ingresa un correo válido del cliente.', true); return; }
    if (mode === 'YAPE') {
      if (!validPayerEmail) { notify('Ingresa un correo válido del cliente.', true); return; }
      if (!validYapePhone) { notify('El celular asociado a Yape debe tener exactamente 9 dígitos.', true); return; }
      if (!validYapeOtp) { notify('Ingresa el código de aprobación de Yape de 6 dígitos.', true); return; }
      if (yapeResult && ['CREATING', 'PROCESSING'].includes(yapeResult.status.toUpperCase())) {
        notify('Hay un intento Yape en verificación. Consulta su estado antes de enviar otro pago.', true);
        return;
      }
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
        setCheckoutStatus({ orderId: result.orderId, status: result.status || 'PENDING', paid: false, amount: result.amount, message: 'Esperando confirmación de Mercado Pago.' });
        setCheckoutError('');
        return;
      }
      if (mode === 'YAPE') {
        const publicKey = import.meta.env.VITE_MERCADOPAGO_PUBLIC_KEY?.trim();
        if (!publicKey) {
          throw new Error('Falta configurar VITE_MERCADOPAGO_PUBLIC_KEY en el frontend.');
        }
        if (!window.MercadoPago) {
          throw new Error('No se pudo cargar MercadoPago.js. Actualiza la página e inténtalo nuevamente.');
        }

        let yapeTokenId = '';
        try {
          const mp = new window.MercadoPago(publicKey);
          const yape = mp.yape({
            otp: yapeOtp,
            phoneNumber: yapePhone.replace(/\D/g, '')
          });
          const token = await yape.create();
          yapeTokenId = token?.id ?? '';
        } finally {
          // El OTP es de un solo uso: nunca se conserva después de solicitar el token.
          setYapeOtp('');
        }

        if (!yapeTokenId) {
          throw new Error('Mercado Pago no devolvió el token Yape. Solicita un nuevo código de aprobación.');
        }

        const result = await api<YapePaymentResult>('/mercadopago/yape', {
          method: 'POST',
          body: JSON.stringify({
            installmentId: selectedInstallment.id,
            partial,
            amount: partial ? value.toFixed(2) : null,
            payerEmail: payerEmail.trim(),
            phoneNumber: yapePhone.replace(/\D/g, ''),
            yapeToken: yapeTokenId
          })
        });
        setYapeResult(result);

        if (result.approved) {
          notify('Pago con Yape acreditado. La cuota fue actualizada.', false);
          await refreshData();
        } else {
          notify(result.message, true);
        }
        return;
      }

      if (mode === 'CASH') {
        await api('/payments', { method: 'POST', body: JSON.stringify({
          installmentId: selectedInstallment.id, amount: value.toFixed(2), reference: reference.trim() || null, fullPayment: !partial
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
    setCheckoutStatus(null);
    setCheckoutError('');
    setYapeResult(null);
      await refreshData();
    } catch (error) {
      notify(errorMessage(error), true);
    } finally {
      setBusy(false);
    }
  }

  if (me.role !== 'ADVISOR') return <div className="payments-page"><section className="payments-panel">La gestión de pagos está disponible para asesores.</section></div>;

  return (
    <main className={`payments-page${embedded ? ' payments-page-embedded' : ''}`}>
      {!embedded && (
        <section className="payments-heading">
          <div>
            <span className="payments-eyebrow">COBRANZAS · {me.agency}</span>
            <h3>Pagos de préstamos</h3>
            <p>Registra abonos y consulta los movimientos aplicados a cada cuota.</p>
          </div>
          <div className="payments-heading-actions">
            <button type="button" className="payments-button secondary" disabled={loading || detailLoading} onClick={() => void refreshData()}>↻ Actualizar</button>
          </div>
        </section>
      )}

      {loadError && <div className="payments-error" role="alert">{loadError}</div>}
      {(loading && !embedded) ? <section className="payments-panel">Cargando préstamos…</section> : loans.length === 0 && !hasLoanSearch && !embedded ? (
        <section className="payments-empty"><span>▤</span><h4>No hay préstamos activos</h4><p>Cuando haya préstamos vigentes en tu sede, podrás registrar aquí sus pagos.</p></section>
      ) : <>
        {!embedded && <section className="payments-panel payments-loans-panel">
          <div className="payments-section-title"><div><span className="payments-step">00</span><h4>Préstamos registrados</h4></div><small>{me.agency}</small></div>
          <div className="payments-loan-filters">
            <label className="payments-field"><span>Nombre o razón social</span><input value={nameFilter} onChange={event => setNameFilter(event.target.value)} placeholder="Buscar cliente o empresa" /></label>
            <label className="payments-field"><span>DNI o RUC</span><input value={documentFilter} onChange={event => { const value = event.target.value; if (/^\d{0,11}$/.test(value)) setDocumentFilter(value); }} inputMode="numeric" maxLength={11} placeholder="8 u 11 dígitos" /></label>
            <label className="payments-field"><span>Tipo de documento</span><select value={documentTypeFilter} onChange={event => setDocumentTypeFilter(event.target.value)}><option value="TODOS">Todos</option><option value="DNI">DNI</option><option value="RUC10">RUC 10</option><option value="RUC20">RUC 20</option></select></label>
            <label><input type="checkbox" checked={includePaidLoans} onChange={event => setIncludePaidLoans(event.target.checked)} /> Incluir pagados</label>
            <button type="button" className="payments-button secondary" onClick={clearLoanFilters}>Limpiar filtros</button>
          </div>
          <div className="payments-alert-legend" aria-label="Leyenda de alertas de cuotas"><span className="overdue">Moroso</span><span className="today">Vence hoy</span><span className="week">Vence esta semana</span><span className="paid">Pagada</span></div>
          <div className="payments-table-wrap"><table className="payments-table payments-loans-table"><thead><tr><th>N.° préstamo</th><th>Cliente</th><th>Documento</th><th>Capital original</th><th>Capital pendiente</th><th>Cuotas</th><th>Estado</th><th>Alerta de cuotas</th><th>Acción</th></tr></thead>
            <tbody>{visibleLoans.length ? visibleLoans.map(loan => <tr key={loan.id} className={`payments-loan-row ${installmentAlertClass(loan)} ${String(loan.id) === selectedLoanId ? 'selected' : ''}`}>
              <td>PR-{String(loan.id).padStart(6, '0')}</td><td>{loan.client}</td><td>{loan.documentType || 'DNI'} · {loan.borrowerDocument || loan.dni}</td><td>{money(loan.principal)}</td><td>{money(loan.outstandingPrincipal)}</td><td>{loan.installments}</td><td>{loan.status}</td><td><span className={`payments-alert-pill ${installmentAlertClass(loan)}`}>{installmentAlertLabel(loan)}{loan.status === 'JUDICIAL' && loan.maxOverdueDays ? ` · ${loan.maxOverdueDays} días` : ''}</span></td><td><button type="button" className="payments-button secondary" onClick={() => chooseLoan(loan)}>{isLoanPayableStatus(loan.status) ? 'Pagar' : 'Ver'}</button></td>
            </tr>) : <tr><td colSpan={9} className="payments-table-empty">No hay préstamos que coincidan con los filtros.</td></tr>}</tbody>
          </table></div>
        </section>}
        {!embedded && <section className="payments-overview">
          <label className="payments-loan-picker"><span>Préstamo</span><select value={selectedLoanId} onChange={event => { setDetailLoading(true); setInstallments([]); setHistory([]); setInstallmentId(''); setAmount(''); setSelectedLoanId(event.target.value); setCheckout(null);
    setCheckoutStatus(null);
    setCheckoutError('');
    setYapeResult(null);
        setYapeOtp(''); }}>
            {visibleLoans.map(loan => <option key={loan.id} value={loan.id}>N.° {String(loan.id).padStart(6, '0')} · {loan.client}</option>)}
          </select></label>
          <article><span>Capital pendiente</span><strong>{money(selectedLoan?.outstandingPrincipal)}</strong><small>Saldo de capital del préstamo</small></article>
          <article><span>Saldo total del préstamo</span><strong>{money(selectedLoan?.totalOutstanding)}</strong><small>Capital, intereses y cargos pendientes</small></article>
        </section>}

        <div className={`payments-layout${embedded ? ' payments-layout-embedded' : ''}`}>
          {embedded && <section className="payments-panel payments-installments-panel payments-installments-readonly">
            <div className="payments-loan-heading">
              <span className="payments-loan-icon" aria-hidden="true">▤</span>
              <div className="payments-loan-heading-content">
                <div className="payments-loan-heading-main">
                  <strong>PR-{String(selectedLoan?.id ?? initialLoan?.id ?? '').padStart(6, '0')} · {selectedLoan?.client ?? initialLoan?.client ?? 'Cargando cliente…'}</strong>
                  {selectedLoan && <span className={`payments-loan-status ${installmentAlertClass(selectedLoan)}`}>{installmentAlertLabel(selectedLoan)}{selectedLoan.status === 'JUDICIAL' && selectedLoan.maxOverdueDays ? ` · ${selectedLoan.maxOverdueDays} días` : ''}</span>}
                </div>
                <small>
                  <span>♙ {selectedLoan?.documentType || initialLoan?.documentType || 'DNI'}: {selectedLoan?.borrowerDocument || selectedLoan?.dni || initialLoan?.borrowerDocument || initialLoan?.dni || '—'}</span>
                  <span>⌖ Sede: {selectedLoan?.agency || initialLoan?.agency || me.agency}</span>
                </small>
              </div>
            </div>
            <div className="payments-installments-table-wrap">
              {detailLoading ? <p className="payments-muted">Cargando cronograma…</p> : <table className="payments-table payments-installments-table">
                <thead><tr><th>N.°</th><th>Vence</th><th>Estado</th><th>Cuota</th><th>Mora</th><th>Total</th></tr></thead>
                <tbody>
                  {installments.map(row => {
                    const visualState = installmentVisualState(row, judicialLoan);
                    const lateFee = installmentLateFee(row);
                    const overdueDays = installmentOverdueDays(row);
                    return <tr key={row.id} className={`payments-installment-row ${visualState}`}>
                      <td>{row.number}</td>
                      <td>{dateLabel(row.dueDate)}</td>
                      <td>
                        <span className={`payments-installment-state ${visualState}`}>{installmentVisualLabel(visualState)}</span>
                        {visualState === 'overdue' && <small className="payments-overdue-days"> · {overdueDays} días</small>}
                      </td>
                      <td>{money(installmentBaseBalance(row))}</td>
                      <td>{lateFee > 0 ? money(lateFee) : '—'}</td>
                      <td><strong>{money(row.outstanding)}</strong></td>
                    </tr>;
                  })}
                  {!installments.length && <tr><td colSpan={6} className="payments-table-empty">No hay cuotas para mostrar.</td></tr>}
                </tbody>
              </table>}
            </div>
            <div className="payments-installments-footer">
              <span>{paidInstallmentsCount} de {installments.length} cuotas pagadas</span>
              <strong>Saldo pendiente: {money(scheduleBalanceTotal)}</strong>
            </div>
            {installmentLegendItems.length > 0 && (
              <div className="payments-alert-legend payments-installments-legend" aria-label="Estados presentes en el cronograma">
                {installmentLegendItems.map(item => <span key={item.state} className={item.className}>{item.label}</span>)}
              </div>
            )}
          </section>}
          <section className="payments-panel payments-form-panel">
            <div className="payments-section-title">
              <div><span className="payments-step">01</span><h4>Registrar pago</h4></div>
              <div className="payments-form-heading-actions">
                <small>{detailLoading ? 'Cargando…' : embedded ? `Cuota ${selectedInstallment?.number ?? '—'}` : `${openInstallments.length} pendientes`}</small>
                {embedded && onBack && <button type="button" className="payments-back-inline" onClick={onBack}>← Volver</button>}
              </div>
            </div>
            {selectedLoan && !isLoanPayableStatus(selectedLoan.status) && <div className="payments-hint">Este préstamo está {selectedLoan.status.toLowerCase()}; solo puedes consultar el cronograma y el historial.</div>}
            {firstPendingInstallment && selectedInstallment && selectedInstallment.number !== firstPendingInstallment.number && <div className="payments-error" role="alert">Prioridad de pago: primero debes cancelar completamente la cuota {firstPendingInstallment.number}.</div>}
            {embedded && !detailLoading && !selectedInstallment && <div className="payments-error" role="alert">No se pudo identificar la cuota seleccionada. Vuelve al cronograma y selecciona una cuota pendiente.</div>}
            {embedded && selectedInstallment && balance <= 0 && <div className="payments-hint">Esta cuota ya no tiene saldo pendiente y no admite nuevos pagos.</div>}
            <form onSubmit={event => void submitPayment(event)}>
              {!embedded && <label className="payments-field"><span>Cuota</span><select value={installmentId} onChange={event => chooseInstallment(event.target.value)} required disabled={detailLoading || !openInstallments.length}>
                {openInstallments.length ? openInstallments.map(row => <option key={row.id} value={row.id}>Cuota {row.number} · vence {dateLabel(row.dueDate)} · saldo {money(row.outstanding)}</option>) : <option value="">No hay cuotas pendientes</option>}
              </select></label>}
              <div className="payments-mode-grid" role="group" aria-label="Método de pago">
                {([{ id: 'CASH', title: 'Efectivo', icon: '▣' }, { id: 'TRANSFER', title: 'Transferencia', icon: '⇄' }, { id: 'MERCADO_PAGO', title: 'Mercado Pago QR', icon: '◈' }, { id: 'YAPE', title: 'Yape', icon: 'Y' }] as const).map(item => <button type="button" key={item.id} className={`payments-mode ${mode === item.id ? 'selected' : ''}`} onClick={() => setPaymentMode(item.id)}><span>{item.icon}</span>{item.title}</button>)}
              </div>
              <fieldset className="payments-amount-options"><legend>Importe del pago</legend>
                <label><input type="radio" name="payment-size" checked={!partial} onChange={() => { setPartial(false); if (selectedInstallment) setAmount(Number(selectedInstallment.outstanding).toFixed(2)); }} /> Pago completo <small>{money(mode === 'CASH' ? cashPayoff : balance)}</small></label>
                <label><input type="radio" name="payment-size" checked={partial} onChange={() => setPartial(true)} /> Abono parcial</label>
              </fieldset>
              <label className="payments-field"><span>Importe (S/)</span><input type="number" inputMode="decimal" min="0.01" max={balance} step="0.01" value={!partial ? (mode === 'CASH' ? cashPayoff : balance).toFixed(2) : amount} onChange={event => setAmount(event.target.value)} readOnly={!partial} required /></label>
              {mode === 'CASH' && partial && <small>El abono en efectivo debe ser múltiplo de S/ 0.10.</small>}

              {mode === 'MERCADO_PAGO' && <label className="payments-field"><span>Correo del cliente</span><input type="email" value={payerEmail} onChange={event => setPayerEmail(event.target.value)} maxLength={128} autoComplete="email" required placeholder="cliente@correo.com" /></label>}
              {mode === 'YAPE' && <>
                <label className="payments-field">
                  <span>Celular del cliente (Yape)</span>
                  <input type="tel" inputMode="numeric" value={yapePhone}
                    onChange={event => setYapePhone(event.target.value.replace(/\D/g, '').slice(0, 9))}
                    maxLength={9} autoComplete="tel" placeholder="9 dígitos" required />
                </label>
                <label className="payments-field">
                  <span>Correo del cliente</span>
                  <input type="email" value={payerEmail} onChange={event => setPayerEmail(event.target.value)}
                    maxLength={128} autoComplete="email" required placeholder="cliente@correo.com" />
                </label>
                <label className="payments-field">
                  <span>Código de aprobación de Yape</span>
                  <input type="password" inputMode="numeric" value={yapeOtp}
                    onChange={event => setYapeOtp(event.target.value.replace(/\D/g, '').slice(0, 6))}
                    maxLength={6} autoComplete="one-time-code" required placeholder="6 dígitos" />
                  <small>El cliente obtiene este código desde su aplicación Yape. Es de un solo uso.</small>
                </label>
                <button type="button" className="payments-button secondary"
                  onClick={() => void reconcilePreviousOrder()}
                  disabled={busy || detailLoading || !selectedInstallment}>
                  {busy ? 'Consultando…' : 'Revisar orden anterior'}
                </button>
              </>}
              {mode === 'CASH' && <label className="payments-field"><span>Referencia / nota <small>Opcional</small></span><input value={reference} onChange={event => setReference(event.target.value)} maxLength={180} placeholder="Ej. recibo o detalle de caja" /></label>}
              {mode === 'TRANSFER' && <>
                {transferDetails.account && transferDetails.cci && transferDetails.holder && <div className="payments-transfer-account" role="note" aria-label="Datos de la cuenta para transferencias">
                  <strong>Datos para realizar la transferencia</strong>
                  <div><span>{transferDetails.bank}</span><b>{transferDetails.account}</b></div>
                  <div><span>CCI</span><b>{transferDetails.cci}</b></div>
                  <div><span>Titular</span><b>{transferDetails.holder}</b></div>
                </div>}
                <label className="payments-field"><span>Código de operación</span><input value={referenceCode} onChange={event => setReferenceCode(event.target.value)} maxLength={100} autoComplete="off" required placeholder="Código indicado por el banco" /></label>
                <label className="payments-upload"><input type="file" accept="image/jpeg,image/png,image/webp,application/pdf" onChange={event => setReceipt(event.target.files?.[0] ?? null)} required /><span className="payments-upload-icon">↑</span><strong>{receipt ? receipt.name : 'Adjuntar comprobante'}</strong><small>{receipt ? `${(receipt.size / 1024 / 1024).toFixed(2)} MB · ${receipt.type}` : 'JPG, PNG, WEBP o PDF · máximo 5 MB'}</small></label>
              </>}
              {embedded && selectedInstallment && <div className="payments-payment-summary" aria-label="Resumen de la cuota y del pago">
                <div><span>Mora</span><strong>{installmentLateFee(selectedInstallment) > 0 ? money(installmentLateFee(selectedInstallment)) : '—'}</strong></div>
                <div><span>Cuota</span><strong>{money(installmentBaseBalance(selectedInstallment))}</strong></div>
                <div><span>Total</span><strong>{money(balance)}</strong></div>
                <div className="payments-payment-summary-total"><span>Este pago</span><strong>{money(validAmount ? (mode === 'CASH' && !partial ? cashPayoff : parsedAmount) : 0)}</strong></div>
              </div>}
              <button className="payments-button primary" type="submit"
                disabled={busy || detailLoading || !selectedLoan || !isLoanPayableStatus(selectedLoan.status) || !selectedInstallment || !validAmount
                  || (mode === 'MERCADO_PAGO' && !validPayerEmail)
                  || (mode === 'YAPE' && (!validPayerEmail || !validYapePhone || !validYapeOtp
                    || Boolean(yapeResult && ['CREATING', 'PROCESSING'].includes(yapeResult.status.toUpperCase()))))
                  || (mode === 'TRANSFER' && (!referenceCode.trim() || !receipt))}>
                {busy ? 'Procesando…' : mode === 'CASH' ? 'Registrar pago en efectivo' : mode === 'TRANSFER' ? 'Registrar transferencia' : mode === 'MERCADO_PAGO' ? 'Generar QR de pago' : 'Pagar con Yape'}
              </button>
            </form>
            {checkout && <div className={`payments-checkout${checkoutStatus?.paid ? ' is-paid' : checkoutStatusIsTerminal(checkoutStatus?.status) ? ' is-failed' : ''}`}>
              {checkoutStatus?.paid ? <>
                <span className="payments-checkout-icon" aria-hidden="true">✓</span>
                <strong>¡Pago exitoso!</strong>
                <p>{money(checkoutStatus.amount)} · Cuota {selectedInstallment?.number ?? checkout.installmentId}</p>
                <small>Mercado Pago confirmó la operación y el sistema actualizó el cronograma. Puedes revisar el movimiento en el historial.</small>
              </> : <>
                <div><strong>{checkoutStatusLabel(checkoutStatus?.status)}</strong><p>Cuota {selectedInstallment?.number ?? checkout.installmentId} · {money(checkout.amount)}</p></div>
                {!checkoutStatusIsTerminal(checkoutStatus?.status) && <>
                  <QRCodeSVG value={checkout.checkoutUrl} size={176} level="M" includeMargin />
                  <a href={checkout.checkoutUrl} target="_blank" rel="noreferrer">Abrir Mercado Pago en otra pestaña ↗</a>
                  <small>Estamos consultando a Mercado Pago cada 3 segundos. El pago solo se marcará como exitoso cuando el proveedor lo confirme.</small>
                </>}
                {checkoutStatusIsTerminal(checkoutStatus?.status) && <small>{checkoutStatus?.message}</small>}
                {checkoutError && <div className="payments-error" role="status">{checkoutError}</div>}
              </>}
            </div>}
            {mode === 'YAPE' && yapeResult && <div className={`payments-yape-result ${yapeResult.approved ? 'is-approved' : yapeResult.status === 'FAILED' ? 'is-failed' : 'is-pending'}`} role="status">
              <strong>{yapeResult.approved ? '¡Pago acreditado!' : yapeResult.status === 'FAILED' ? 'Pago no aprobado' : 'Pago en verificación'}</strong>
              <p>{money(yapeResult.amount)} · Cuota {selectedInstallment?.number ?? yapeResult.installmentId}</p>
              <small>{yapeResult.message}</small>
              {!yapeResult.approved && ['CREATING', 'PROCESSING'].includes(yapeResult.status.toUpperCase()) &&
                <button type="button" className="payments-button secondary" onClick={() => void checkYapeStatus()} disabled={busy}>Consultar estado</button>}
            </div>}
          </section>

          {!embedded && <section className="payments-panel payments-installments-panel">
            <div className="payments-section-title"><div><span className="payments-step">02</span><h4>Estado de cuotas</h4></div></div>
            {detailLoading ? <p className="payments-muted">Cargando cronograma…</p> : <div className="payments-installments">
              {installments.map(row => <button type="button" key={row.id} className={`payments-installment ${String(row.id) === installmentId ? 'active' : ''} ${Number(row.outstanding) <= 0 ? 'paid' : ''}`} disabled={Number(row.outstanding) <= 0} onClick={() => chooseInstallment(String(row.id))}>
                <span className="payments-installment-number">{Number(row.outstanding) <= 0 ? '✓' : String(row.number).padStart(2, '0')}</span><span className="payments-installment-info"><strong>Cuota {row.number}</strong><small>Vence {dateLabel(row.dueDate)}</small></span><span className="payments-installment-balance"><strong>{money(row.outstanding)}</strong><small>{Number(row.outstanding) <= 0 ? 'Pagada' : row.status}</small></span>
              </button>)}
            </div>}
          </section>}
        </div>

        <section className="payments-panel payments-history-panel">
          <div className="payments-section-title"><div><span className="payments-step">03</span><h4>Historial de pagos</h4></div><span className="payments-history-count">{history.length} registros</span></div>
          {historyError && <div className="payments-error" role="alert">No se pudo cargar el historial: {historyError}</div>}
          <div className="payments-table-wrap"><table className="payments-table"><thead><tr><th>Fecha</th><th>Cuota</th><th>Método</th><th>Importe</th><th>Referencia</th><th>Estado</th><th>Comprobante</th></tr></thead>
            <tbody>{history.length ? history.map(payment => <tr key={payment.id}><td>{dateLabel(payment.paidAt)}</td><td>{payment.installmentNumber ? `Cuota ${payment.installmentNumber}` : `#${payment.installmentId}`}</td><td>{modeLabel(payment.method)}</td><td><strong>{money(payment.amount)}</strong></td><td>{payment.reference || '—'}</td><td><span className="payments-status">{payment.status}</span></td><td>{payment.receipt?.startsWith('http') ? <a href={payment.receipt} target="_blank" rel="noreferrer">Ver adjunto ↗</a> : payment.receipt ? <span title={payment.receipt}>Adjunto guardado</span> : null}<button type="button" className="payments-receipt-button" disabled={!selectedLoan} onClick={() => selectedLoan && setReceiptInfo({ payment, loan: selectedLoan })}>Imprimir comprobante</button></td></tr>) : <tr><td colSpan={7} className="payments-table-empty">Aún no hay pagos registrados para este préstamo.</td></tr>}</tbody>
          </table></div>
        </section>
        {receiptInfo && createPortal(
    <ComprobantePago
        payment={receiptInfo.payment}
        loan={receiptInfo.loan}
        onClose={() => setReceiptInfo(null)}
    />,
    document.body
)}
      </>}
    </main>
  );
}
