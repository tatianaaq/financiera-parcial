
import {
  useCallback,
  useEffect,
  useRef,
  useState,
  type FormEvent
} from 'react';

import { api, money } from '../../api/api';

import type {
  Agency,
  Client,
  Installment,
  Loan,
  Me
} from '../../types/models';

import { Modal } from '../../components/Modal';
import { SkeletonRows } from '../../components/SkeletonRows';

import {
  NationalClientSearch,
  type NationalClient
} from '../clientes/NationalClientSearch';

import type { LinkedDocument } from '../clientes/RucLookup';
import { loanIdentity } from '../../utils/loanIdentity';
import { isJudicialInstallment } from '../../utils/judicialStatus';
import { CronogramaImprimible } from './CronogramaImprimible';
import { ContratoPrestamo } from './ContratoPrestamo';
import { Pagos } from '../Pagos';
import './Prestamos.css';

type ProposedInstallment = {
  number: number;
  dueDate: string;
  principal: number;
  interest: number;
  total: number;
};

type LoanEvaluation = {
  loanDate: string;
  quoteDate: string;
  schedulePreview: ProposedInstallment[];
  borrowerName: string;
  borrowerDocument: string;
  documentType: string;
  responsibleDni: string;
  client: string;
  dni: string;
  agency: string;
  principal: number;
  installments: number;
  monthlyPaymentEstimate: number;
  totalPaymentEstimate: number;
  availableOriginalCapital: number;
  annualRate: number;
};

type EvaluationBody = {
  clientId: number;
  loanDate: string;
  amount: string;
  installments: string;
  documentType: string;
  documentNumber: string;
};

type DocumentFilter = 'all' | 'DNI' | 'RUC10' | 'RUC20';
type LoanListFilter = 'DEFAULT' | 'MOROSO' | 'VIGENTE_MES' | 'PAGADO' | 'JUDICIAL';
type View = 'list' | 'detail' | 'schedule';

function loanCode(id: number): string {
  return `PR-${String(id).padStart(6, '0')}`;
}

function formatDate(value: string): string {
  const match = value?.match(/^(\d{4})-(\d{2})-(\d{2})/);

  return match
      ? `${match[3]}/${match[2]}/${match[1]}`
      : value || '—';
}

function formatRate(value?: number): string {
  return value == null
      ? 'No registrada'
      : `${(value * 100).toLocaleString('es-PE', {
        maximumFractionDigits: 2
      })}%`;
}

function todayInLimaIso(): string {
  const parts = new Intl.DateTimeFormat('en-US', {
    timeZone: 'America/Lima',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit'
  }).formatToParts(new Date());

  const part = (type: string) =>
      parts.find(value => value.type === type)?.value ?? '';

  return `${part('year')}-${part('month')}-${part('day')}`;
}

function getLoanType(
    loan: Loan
): 'DNI' | 'RUC10' | 'RUC20' {
  const document = String(
      loan.borrowerDocument || loan.dni || ''
  ).trim();

  const explicit = loan.documentType;

  if (
      explicit === 'DNI' ||
      explicit === 'RUC10' ||
      explicit === 'RUC20'
  ) {
    return explicit;
  }

  if (document.length === 8) return 'DNI';
  if (document.startsWith('10')) return 'RUC10';
  return 'RUC20';
}

function loanStatusText(status: string): string {
  if (status === 'ACTIVO') return 'Activo';
  if (status === 'FINALIZADO') return 'Finalizado';
  if (status === 'JUDICIAL') return 'Judicial';
  if (status === 'MOROSO') return 'Moroso';
  if (status === 'PAGADO' || status === 'PAGADA') return 'Pagado';
  return status;
}

function isLoanPayableStatus(status: string): boolean {
  return !['JUDICIAL', 'FINALIZADO', 'PAGADO', 'PAGADA', 'CANCELADO', 'CERRADO'].includes(
      String(status || '').toUpperCase()
  );
}

// Devuelve el domingo de la semana actual usando la fecha de Perú.
// Se trabaja con YYYY-MM-DD como fecha calendario para evitar desfases horarios.
function currentWeekEndInLimaIso(): string {
  const today = todayInLimaIso();
  const [year, month, day] = today.split('-').map(Number);
  const date = new Date(Date.UTC(year, month - 1, day));
  const dayOfWeek = date.getUTCDay(); // domingo = 0
  const daysUntilSunday = dayOfWeek === 0 ? 0 : 7 - dayOfWeek;
  date.setUTCDate(date.getUTCDate() + daysUntilSunday);
  return [
    date.getUTCFullYear(),
    String(date.getUTCMonth() + 1).padStart(2, '0'),
    String(date.getUTCDate()).padStart(2, '0')
  ].join('-');
}

function installmentLateFeeValue(row: Installment): number {
  return Math.max(0, Number(row.lateFeeOutstanding ?? 0));
}

function installmentBaseOutstandingValue(row: Installment): number {
  return Math.max(0, Number(row.outstanding ?? 0) - installmentLateFeeValue(row));
}

function installmentColorClass(row: Installment, judicial = false): string {
  // El pago tiene prioridad: una cuota cancelada siempre es negra.
  if (row.status === 'PAGADA' || Number(row.outstanding) <= 0) return 'pagada';

  if (judicial || isJudicialInstallment(row)) return 'judicial';
  const dueDate = String(row.dueDate || '').slice(0, 10);
  if (!/^\d{4}-\d{2}-\d{2}$/.test(dueDate)) return 'sin-alerta';

  const today = todayInLimaIso();
  const weekEnd = currentWeekEndInLimaIso();

  // Solo se asignan los cuatro colores exigidos.
  // Las cuotas futuras fuera de esta semana conservan el estilo normal de la tabla.
  if (dueDate < today) return 'vencida';
  if (dueDate === today) return 'vence-hoy';
  if (dueDate <= weekEnd) return 'vence-semana';
  return 'sin-alerta';
}

function loanAlertClass(loan: Loan): string {
  if (loan.status === 'JUDICIAL') return 'judicial';
  if (loan.installmentAlert) {
    const alert = loan.installmentAlert.toLowerCase().replace(/_/g, '-');
    return alert === 'al-dia' ? 'sin-alerta' : alert;
  }
  if (loan.hasOverdueInstallments) return 'moroso';
  if (loan.hasDueToday) return 'vence-hoy';
  if (loan.hasDueThisWeek) return 'vence-semana';
  if (Number(loan.totalOutstanding ?? loan.outstandingPrincipal) <= 0) return 'pagada';
  return 'sin-alerta';
}

function loanAlertText(loan: Loan): string {
  const alert = loanAlertClass(loan);
  if (alert === 'judicial') return 'Judicial';
  if (alert === 'moroso') return 'Moroso';
  if (alert === 'vence-hoy') return 'Vence hoy';
  if (alert === 'vence-semana') return 'Vence esta semana';
  if (alert === 'pagada') return 'Pagado';
  return '—';
}

function matchesLoanListFilter(loan: Loan, filter: LoanListFilter): boolean {
  const status = String(loan.status || '').toUpperCase();
  const alert = String(loan.installmentAlert || '').toUpperCase();
  const terminal = ['JUDICIAL', 'FINALIZADO', 'PAGADO', 'PAGADA', 'CANCELADO', 'CERRADO'].includes(status);

  switch (filter) {
    case 'MOROSO':
      return status !== 'JUDICIAL'
        && !['FINALIZADO', 'PAGADO', 'PAGADA', 'CANCELADO', 'CERRADO'].includes(status)
        && (Boolean(loan.hasOverdueInstallments) || alert === 'MOROSO');
    case 'VIGENTE_MES':
      return Boolean(loan.hasCurrentMonthInstallments)
        && !Boolean(loan.hasOverdueInstallments)
        && !terminal
        && Number(loan.pendingInstallmentCount ?? 1) > 0;
    case 'PAGADO':
      return status !== 'JUDICIAL' && (
        ['PAGADO', 'PAGADA', 'FINALIZADO', 'CANCELADO', 'CERRADO'].includes(status)
          || alert === 'PAGADA'
          || Number(loan.pendingInstallmentCount ?? 1) <= 0
          || Number(loan.totalOutstanding ?? loan.outstandingPrincipal) <= 0
      );
    case 'JUDICIAL':
      return status === 'JUDICIAL';
    default:
      return true;
  }
}

function installmentStatusText(status: string): string {
  if (status === 'PAGADA') return 'Pagada';
  if (status === 'VENCIDA') return 'Vencida';
  if (status === 'PENDIENTE') return 'Pendiente';
  return status;
}

function installmentDisplayText(row: Installment, judicial = false): string {
  const color = installmentColorClass(row, judicial);
  if (color === 'vence-hoy') return 'Vence hoy';
  if (color === 'vence-semana') return 'Vence esta semana';
  if (color === 'judicial') return 'Judicial';
  if (color === 'vencida') return 'Morosa';
  if (color === 'pagada') return 'Pagada';
  return installmentStatusText(row.status);
}

function ScheduleTable({
                         rows,
                         canPay,
                         judicial,
                         onPay
                       }: {
  rows: Installment[];
  canPay: boolean;
  judicial: boolean;
  onPay: (row: Installment) => void;
}) {
  return (
      <div className="prestamos-table-scroll">
        <table className="prestamos-table">
          <thead>
          <tr>
            <th>N.°</th>
            <th>Vencimiento</th>
            <th>Cuota</th>
            <th>Capital</th>
            <th>Interés</th>
            <th>Pagado</th>
            <th>Saldo de cuota</th>
            <th>Mora</th>
            <th>Total</th>
            <th>Estado</th>
            {canPay && <th>Pago</th>}
          </tr>
          </thead>

          <tbody>
          {rows.map(row => (
              <tr key={row.id} className={`prestamos-cuota-fila ${installmentColorClass(row, judicial)}`}>
                <td>{row.number}</td>
                <td>{formatDate(row.dueDate)}</td>
                <td>
                  {money(
                      Number(row.principal) +
                      Number(row.interest)
                  )}
                </td>
                <td>{money(row.principal)}</td>
                <td>{money(row.interest)}</td>
                <td>{money(row.paid)}</td>
                <td>{money(installmentBaseOutstandingValue(row))}</td>
                <td>{installmentLateFeeValue(row) > 0 ? money(installmentLateFeeValue(row)) : '—'}</td>
                <td><strong>{money(row.outstanding)}</strong></td>
                <td>
                <span
                    className={`prestamos-cuota-estado ${installmentColorClass(row, judicial)}`}
                >
                  {installmentDisplayText(row, judicial)}
                </span>
                </td>
                {canPay && (
                    <td>
                      {Number(row.outstanding) > 0 ? (
                          <button
                              type="button"
                              className="prestamos-pagar-btn"
                              onClick={() => onPay(row)}
                          >
                            Pagar
                          </button>
                      ) : (
                          <span className="prestamos-qr-sin-accion">—</span>
                      )}
                    </td>
                )}
              </tr>
          ))}
          </tbody>
        </table>
      </div>
  );
}

export function Prestamos({
                            me,
                            notify,
                            selectedClientId,
                            clearSelectedClient,
                            initialAgencyId,
                            goToClients,
                            initialDni,
                            loanDocument
                          }: {
  me: Me;
  notify: (message: string, error?: boolean) => void;
  selectedClientId?: number;
  clearSelectedClient: () => void;
  initialAgencyId?: string;
  openClient: (clientId: number) => void;
  goToClients: () => void;
  initialDni?: string;
  loanDocument?: LinkedDocument;
}) {
  const isAdmin = me.role === 'ADMIN';
  const isAdvisor = me.role === 'ADVISOR';

  // Datos de la cartera
  const [loans, setLoans] = useState<Loan[]>([]);
  const [clients, setClients] = useState<Client[]>([]);
  const [agencies, setAgencies] = useState<Agency[]>([]);
  const [loading, setLoading] = useState(true);
  const [loanLoading, setLoanLoading] = useState(false);

  // Filtros
  const [nameQuery, setNameQuery] = useState('');
  const [documentQuery, setDocumentQuery] = useState('');

  const [documentFilter, setDocumentFilter] =
      useState<DocumentFilter>('all');
  const [loanListFilter, setLoanListFilter] =
      useState<LoanListFilter>('DEFAULT');

  const [agencyId, setAgencyId] =
      useState(initialAgencyId ?? '');

  // Consulta de clientes
  const [showNationalSearch, setShowNationalSearch] =
      useState(false);

  // Otorgamiento
  const [create, setCreate] = useState(false);

  const [prefilledClientId, setPrefilledClientId] =
      useState<number>();

  const [amountInput, setAmountInput] = useState('');
  const [installmentsInput, setInstallmentsInput] =
      useState('6');
  const [loanDateInput, setLoanDateInput] = useState(todayInLimaIso());
  const [createdLoanConfirmation, setCreatedLoanConfirmation] = useState<Loan | null>(null);

  const [amountError, setAmountError] = useState('');
  const [installmentsError, setInstallmentsError] =
      useState('');

  const [evaluation, setEvaluation] = useState<{
    body: EvaluationBody;
    result: LoanEvaluation;
  }>();

  const [clientAccepted, setClientAccepted] = useState(false);
  const [confirmBusy, setConfirmBusy] = useState(false);
  const confirmationLock = useRef(false);

  // Cronograma y contrato
  const [view, setView] = useState<View>('list');
  const [selectedLoan, setSelectedLoan] = useState<Loan>();
  const [schedule, setSchedule] = useState<Installment[]>([]);
  const [contractOpen, setContractOpen] = useState(false);
  const [paymentInstallment, setPaymentInstallment] =
      useState<Installment | null>(null);
  const [priorityAlert, setPriorityAlert] = useState<{
    installmentNumber: number;
  } | null>(null);

  // Obtener préstamos desde el backend
  const load = useCallback(async () => {
    setLoading(true);

    try {
      const params = new URLSearchParams();
      if (isAdmin && agencyId) params.set('agencyId', agencyId);
      if (nameQuery.trim()) params.set('name', nameQuery.trim());
      if (documentQuery.trim()) params.set('document', documentQuery.trim());
      if (loanListFilter !== 'DEFAULT') params.set('portfolioFilter', loanListFilter);
      const query = params.toString();
      const records = await api<Loan[]>(`/loans${query ? `?${query}` : ''}`);
      setLoans(records);
    } catch (error) {
      notify(
          error instanceof Error
              ? error.message
              : 'No se pudieron cargar los préstamos.',
          true
      );
    } finally {
      setLoading(false);
    }
  }, [isAdmin, agencyId, nameQuery, documentQuery, loanListFilter, notify]);

  useEffect(() => {
    void load();
  }, [load]);

  // Actualiza la cartera al cambiar el día en Perú. Así, si el módulo queda
  // abierto al iniciar un nuevo mes, vuelve a consultar al backend y recalcula
  // qué préstamos tienen cuotas pendientes del mes vigente.
  useEffect(() => {
    let currentDate = todayInLimaIso();

    const intervalId = window.setInterval(() => {
      const nextDate = todayInLimaIso();

      if (nextDate !== currentDate) {
        currentDate = nextDate;
        void load();
      }
    }, 60_000);

    return () => window.clearInterval(intervalId);
  }, [load]);

  // Agencias disponibles para el administrador
  useEffect(() => {
    if (!isAdmin) return;

    api<Agency[]>('/admin/agencies')
        .then(setAgencies)
        .catch(error =>
            notify(
                error instanceof Error
                    ? error.message
                    : 'No se pudieron cargar las agencias.',
                true
            )
        );
  }, [isAdmin, notify]);

  // Cliente recibido desde el módulo Clientes
  useEffect(() => {
    if (selectedClientId === undefined || !isAdvisor) {
      return;
    }

    let active = true;

    async function loadSelectedClient() {
      const records = await api<Client[]>('/clients');

      if (
          records.some(
              client => client.id === selectedClientId
          )
      ) {
        return records;
      }

      if (!initialDni || !/^\d{8}$/.test(initialDni)) {
        throw new Error(
            'No se recibió un DNI válido del cliente.'
        );
      }

      const national = await api<NationalClient>(
          `/clients/national?dni=${encodeURIComponent(initialDni)}`
      );

      if (
          national.id !== selectedClientId ||
          !national.active
      ) {
        throw new Error(
            'El cliente no está disponible para solicitar un préstamo.'
        );
      }

      return [
        {
          id: national.id,
          dni: national.dni,
          names: national.names,
          surnames: national.surnames,
          agency: national.agency,
          agencyId: national.agencyId,
          registeredAt: '',
          active: national.active
        },
        ...records
      ];
    }

    void loadSelectedClient()
        .then(records => {
          if (!active) return;

          setClients(records);
          setPrefilledClientId(selectedClientId);
          setAmountInput('');
          setInstallmentsInput('6');
          setLoanDateInput(todayInLimaIso());
          setEvaluation(undefined);
          setClientAccepted(false);
          setCreate(true);
        })
        .catch(error => {
          if (!active) return;

          notify(
              error instanceof Error
                  ? error.message
                  : 'No se pudo cargar el cliente.',
              true
          );
        });

    return () => {
      active = false;
    };
  }, [
    selectedClientId,
    initialDni,
    isAdvisor,
    notify
  ]);

  // FILTROS AUTOMÁTICOS
  const visible = loans
      .filter(loan => {
        const identity = loanIdentity(loan);

        const nameText = [
          identity.name,
          loan.client,
          loan.companyName,
          loan.representativeName
        ]
            .filter(Boolean)
            .join(' ')
            .toLocaleLowerCase('es');

        const document = String(
            identity.document ||
            loan.borrowerDocument ||
            loan.dni ||
            ''
        );

        const normalizedName = nameQuery
            .trim()
            .toLocaleLowerCase('es');

        const nameMatches =
            nameText.includes(normalizedName);

        const documentMatches =
            document.includes(documentQuery.trim());

        const typeMatches =
            documentFilter === 'all' ||
            getLoanType(loan) === documentFilter;

        const portfolioMatches = matchesLoanListFilter(loan, loanListFilter);

        return (
            nameMatches &&
            documentMatches &&
            typeMatches &&
            portfolioMatches
        );
      })
      .sort((a, b) => b.id - a.id);

  const visibleLoanLegendItems = [
    { key: 'judicial', className: 'color-judicial', label: 'Judicial' },
    { key: 'moroso', className: 'color-moroso', label: 'Moroso' },
    { key: 'vence-hoy', className: 'color-hoy', label: 'Vence hoy' },
    { key: 'vence-semana', className: 'color-semana', label: 'Vence esta semana' },
    { key: 'pagada', className: 'color-pagada', label: 'Pagada' }
  ].filter(item => visible.some(loan => loanAlertClass(loan) === item.key));

  const showAgencyColumn = isAdmin || visible.some(loan =>
      loan.agencyId != null && Number(loan.agencyId) !== Number(me.agencyId)
  );

  function clearFilters() {
    setNameQuery('');
    setDocumentQuery('');
    setDocumentFilter('all');
    setLoanListFilter('DEFAULT');
    setAgencyId('');
  }

  // Abrir evaluación de préstamo
  async function newLoan(clientId?: number) {
    if (!isAdvisor) return;

    try {
      const records = await api<Client[]>('/clients');

      if (!records.length) {
        notify(
            'Primero registra un cliente en el módulo Clientes.',
            true
        );
        return;
      }

      if (
          clientId !== undefined &&
          !records.some(client => client.id === clientId)
      ) {
        notify(
            'El cliente no está disponible en esta sede.',
            true
        );
        return;
      }

      const ordered = clientId === undefined
          ? records
          : [
            ...records.filter(
                client => client.id === clientId
            ),
            ...records.filter(
                client => client.id !== clientId
            )
          ];

      setClients(ordered);
      setPrefilledClientId(clientId);
      setAmountInput('');
      setInstallmentsInput('6');
      setLoanDateInput(todayInLimaIso());
      setAmountError('');
      setInstallmentsError('');
      setEvaluation(undefined);
      setClientAccepted(false);
      setCreate(true);
    } catch (error) {
      notify(
          error instanceof Error
              ? error.message
              : 'No se pudo abrir el formulario.',
          true
      );
    }
  }

  // Evaluación desde consulta nacional
  function requestLoanFromNational(
      client: NationalClient
  ) {
    if (
        !isAdvisor ||
        !client.active ||
        client.hasOverdueInstallments ||
        client.availableOriginalCapital < 1
    ) {
      return;
    }

    setClients([
      {
        id: client.id,
        dni: client.dni,
        names: client.names,
        surnames: client.surnames,
        agency: client.agency,
        agencyId: client.agencyId,
        registeredAt: '',
        active: client.active
      }
    ]);

    setPrefilledClientId(client.id);
    setAmountInput('');
    setInstallmentsInput('6');
    setLoanDateInput(todayInLimaIso());
    setAmountError('');
    setInstallmentsError('');
    setEvaluation(undefined);
    setClientAccepted(false);
    setShowNationalSearch(false);
    setCreate(true);
  }

  // Enviar evaluación al backend
  async function evaluate(
      event: FormEvent<HTMLFormElement>
  ) {
    event.preventDefault();

    const form = new FormData(event.currentTarget);

    const clientId = loanDocument
        ? loanDocument.clientId
        : Number(form.get('clientId'));

    if (
        !/^\d+$/.test(amountInput) ||
        Number(amountInput) < 1 ||
        Number(amountInput) > 10000
    ) {
      setAmountError(
          'El monto debe ser un entero entre S/ 1 y S/ 10,000.'
      );
      return;
    }

    if (
        !/^\d+$/.test(installmentsInput) ||
        Number(installmentsInput) < 1 ||
        Number(installmentsInput) > 36
    ) {
      setInstallmentsError(
          'El número de cuotas debe estar entre 1 y 36.'
      );
      return;
    }

    setAmountError('');
    setInstallmentsError('');

    const body: EvaluationBody = {
      clientId,
      loanDate: loanDateInput,
      amount: amountInput,
      installments: installmentsInput,
      documentType:
          loanDocument?.documentType ?? 'DNI',
      documentNumber:
          loanDocument?.documentNumber ??
          clients.find(
              client => client.id === clientId
          )?.dni ??
          initialDni ??
          ''
    };

    try {
      const result = await api<LoanEvaluation>(
          '/loans/evaluation',
          {
            method: 'POST',
            body: JSON.stringify(body)
          }
      );

      setEvaluation({ body, result });
      setClientAccepted(false);
    } catch (error) {
      notify(
          error instanceof Error
              ? error.message
              : 'No se pudo evaluar el préstamo.',
          true
      );
    }
  }

  // Registrar préstamo aceptado
  async function confirmLoan() {
    if (
        !evaluation ||
        !clientAccepted ||
        confirmationLock.current
    ) {
      return;
    }

    confirmationLock.current = true;
    setConfirmBusy(true);

    try {
      const created = await api<Loan>('/loans', {
        method: 'POST',
        body: JSON.stringify({
          ...evaluation.body,
          quoteDate: evaluation.result.quoteDate,
          customerAccepted: true
        })
      });

      setCreate(false);
      setEvaluation(undefined);
      setClientAccepted(false);
      setPrefilledClientId(undefined);
      clearSelectedClient();

      await load();
      setCreatedLoanConfirmation(created);
    } catch (error) {
      notify(
          error instanceof Error
              ? error.message
              : 'No se pudo registrar el préstamo.',
          true
      );
    } finally {
      confirmationLock.current = false;
      setConfirmBusy(false);
    }
  }

  function closeLoanForm() {
    if (confirmBusy) return;

    setCreate(false);
    setEvaluation(undefined);
    setClientAccepted(false);
    setPrefilledClientId(undefined);
    setAmountInput('');
    setInstallmentsInput('6');
    setLoanDateInput(todayInLimaIso());
    setAmountError('');
    setInstallmentsError('');
    clearSelectedClient();
  }

  async function acceptCreatedLoanConfirmation() {
    const created = createdLoanConfirmation;
    setCreatedLoanConfirmation(null);
    if (created) await openLoan(created, 'schedule');
  }

  function rejectProposal() {
    if (confirmBusy) return;

    closeLoanForm();

    notify(
        'El cliente no aceptó la propuesta. No se registró el préstamo.'
    );
  }

  // Cargar cronograma real
  async function openLoan(
      loan: Loan,
      next: 'detail' | 'schedule'
  ) {
    if (loanLoading) return;
    if (!isAdmin && loan.agencyId != null && Number(loan.agencyId) !== Number(me.agencyId)) {
      notify('Este préstamo pertenece a otra sede. Solo puedes consultar sus datos básicos desde la búsqueda.', true);
      return;
    }

    setLoanLoading(true);

    try {
      const rows = await api<Installment[]>(
          `/loans/${loan.id}/schedule`
      );

      setContractOpen(false);
      setSelectedLoan(loan);
      setSchedule(rows);
      setView(next);
    } catch (error) {
      notify(
          error instanceof Error
              ? error.message
              : 'No se pudo cargar el cronograma.',
          true
      );
    } finally {
      setLoanLoading(false);
    }
  }

  function startPayment(row: Installment) {
    if (!isAdvisor) {
      notify('Solo el asesor de la sucursal puede registrar pagos.', true);
      return;
    }

    if (!selectedLoan || !isLoanPayableStatus(selectedLoan.status)) {
      notify('Solo se pueden registrar pagos para préstamos activos.', true);
      return;
    }

    if (Number(row.outstanding) <= 0) {
      notify('Esta cuota ya no tiene saldo pendiente.', true);
      return;
    }

    const firstPending = [...schedule]
        .filter(item => Number(item.outstanding) > 0)
        .sort((a, b) => a.number - b.number)[0];
    if (firstPending && row.number > firstPending.number) {
      setPriorityAlert({ installmentNumber: firstPending.number });
      return;
    }

    setPaymentInstallment(row);
  }

  async function backFromPayment() {
    if (!selectedLoan) {
      setPaymentInstallment(null);
      return;
    }

    const loanId = selectedLoan.id;
    setLoanLoading(true);

    try {
      const params = new URLSearchParams();
      if (nameQuery.trim()) params.set('name', nameQuery.trim());
      if (documentQuery.trim()) params.set('document', documentQuery.trim());
      const query = params.toString();
      const [rows, records] = await Promise.all([
        api<Installment[]>(`/loans/${loanId}/schedule`),
        api<Loan[]>(`/loans${query ? `?${query}` : ''}`)
      ]);

      setSchedule(rows);
      setLoans(records);
      const updatedLoan = records.find(loan => loan.id === loanId);
      if (updatedLoan) {
        setSelectedLoan(updatedLoan);
      } else if (rows.length > 0 && rows.every(row => Number(row.outstanding) <= 0)) {
        // El asesor ya saldó todas las cuotas: el backend lo excluye de la cartera
        // inicial, así que actualizamos el detalle abierto sin conservar datos viejos.
        setSelectedLoan({
          ...selectedLoan,
          status: 'PAGADO',
          outstandingPrincipal: 0,
          totalOutstanding: 0,
          pendingInstallmentCount: 0,
          hasOverdueInstallments: false,
          hasDueToday: false,
          hasDueThisWeek: false,
          hasCurrentMonthInstallments: false,
          installmentAlert: 'PAGADA'
        });
      }
    } catch (error) {
      notify(
        error instanceof Error
          ? error.message
          : 'No se pudo actualizar el cronograma.',
        true
      );
    } finally {
      setPaymentInstallment(null);
      setLoanLoading(false);
    }
  }

  function backToLoans() {
    setView('list');
    setSelectedLoan(undefined);
    setSchedule([]);
    setContractOpen(false);
  }

  // PANTALLA DE CRONOGRAMA
  if (view !== 'list' && selectedLoan) {
    if (paymentInstallment) {
      return (
        <Pagos
          key={`${selectedLoan.id}:${paymentInstallment.id}`}
          me={me}
          notify={notify}
          initialLoan={selectedLoan}
          initialInstallmentId={paymentInstallment.id}
          onBack={() => void backFromPayment()}
        />
      );
    }

    const identity = loanIdentity(selectedLoan);

    const paidRows = schedule.filter(
        row => Number(row.outstanding) <= 0
    );

    const pendingRows = schedule.filter(
        row => Number(row.outstanding) > 0
    );

    const overdueRows = pendingRows.filter(
        row => row.dueDate < todayInLimaIso()
    );

    const totalScheduled = schedule.reduce(
        (sum, row) =>
            sum +
            Number(row.principal) +
            Number(row.interest),
        0
    );

    return (
        <div className="loan-workspace prestamos-nuevo">
          {priorityAlert && (
              <Modal
                  title="Prioridad de pago"
                  modalClassName="loan-priority-modal"
                  close={() => setPriorityAlert(null)}
              >
                <div className="loan-priority-confirmation">
                  <span className="loan-priority-symbol" aria-hidden="true">!</span>
                  <h4>No puedes pagar esta cuota todavía.</h4>
                  <p>
                    Primero debes cancelar completamente la cuota{' '}
                    {priorityAlert.installmentNumber}.
                  </p>
                  <button
                      type="button"
                      className="primary"
                      onClick={() => setPriorityAlert(null)}
                  >
                    Aceptar
                  </button>
                </div>
              </Modal>
          )}
          <section className="panel prestamos-crono-header">
            <div className="prestamos-crono-persona">
            <span className="prestamos-label">
              {view === 'schedule'
                  ? 'CRONOGRAMA DE PAGOS'
                  : 'DETALLE DEL PRÉSTAMO'}
            </span>

              <h3>
                Préstamo N.°{' '}
                {String(selectedLoan.id).padStart(6, '0')}
              </h3>

              <p>{identity.name}</p>

              <p>
                {identity.document}

                {identity.isRuc && (
                    <>
                      {' · '}DNI responsable:{' '}
                      {identity.responsibleDni}
                    </>
                )}
              </p>
            </div>

            <div className="prestamos-crono-resumen-datos">
              <div>
                <small>Capital</small>
                <strong>
                  {money(selectedLoan.principal)}
                </strong>
              </div>

              <div>
                <small>Cuotas</small>
                <strong>{selectedLoan.installments}</strong>
              </div>

              <div>
                <small>Estado</small>

                <span
                    className={`prestamos-estado ${
                        selectedLoan.status === 'ACTIVO'
                            ? 'activo'
                            : selectedLoan.status === 'JUDICIAL' ? 'judicial' : 'finalizado'
                    }`}
                >
                {loanStatusText(selectedLoan.status)}
              </span>
              </div>
            </div>

            <div className="prestamos-crono-botones">
              <button
                  type="button"
                  className="prestamos-btn-outline"
                  onClick={backToLoans}
              >
                ← Volver
              </button>

              {view === 'detail' && (
                  <button
                      type="button"
                      className="prestamos-btn-outline"
                      onClick={() => setView('schedule')}
                  >
                    Ver cronograma
                  </button>
              )}

              <button
                  type="button"
                  className="prestamos-btn-primary"
                  disabled={!schedule.length}
                  onClick={() => window.print()}
              >
                Imprimir cronograma
              </button>

              <button
                  type="button"
                  className="prestamos-btn-outline"
                  disabled={!schedule.length}
                  onClick={() => setContractOpen(true)}
              >
                Ver contrato / PDF
              </button>
            </div>
          </section>

          <section className="panel prestamos-crono-indicadores">
            <article>
              <span className="prestamos-kpi-icon verde">✓</span>
              <div>
                <small>Pagadas</small>
                <strong>
                  {paidRows.length} de {schedule.length}
                </strong>
              </div>
            </article>

            <article>
              <span className="prestamos-kpi-icon naranja">◷</span>
              <div>
                <small>Pendientes</small>
                <strong>
                  {pendingRows.length} de {schedule.length}
                </strong>
              </div>
            </article>

            <article>
              <span className="prestamos-kpi-icon azul">▥</span>
              <div>
                <small>Capital pendiente</small>
                <strong>
                  {money(selectedLoan.outstandingPrincipal)}
                </strong>
              </div>
            </article>
          </section>

          {view === 'detail' && (
              <section className="panel prestamos-detalle">
                <h3>Información registrada</h3>

                <div className="prestamos-detalle-grid">
                  <div>
                    <small>Prestatario</small>
                    <strong>{identity.name}</strong>
                  </div>

                  <div>
                    <small>Documento</small>
                    <strong>{identity.document}</strong>
                  </div>

                  {identity.isRuc && (
                      <div>
                        <small>DNI responsable</small>
                        <strong>{identity.responsibleDni}</strong>
                      </div>
                  )}

                  {identity.representative && (
                      <div>
                        <small>Representante</small>
                        <strong>{identity.representative}</strong>
                      </div>
                  )}

                  <div>
                    <small>Agencia</small>
                    <strong>{selectedLoan.agency}</strong>
                  </div>

                  <div>
                    <small>Desembolso</small>
                    <strong>
                      {formatDate(selectedLoan.disbursedAt)}
                    </strong>
                  </div>

                  <div>
                    <small>TEA</small>
                    <strong>
                      {formatRate(selectedLoan.annualRate)}
                    </strong>
                  </div>

                  <div>
                    <small>Cuotas vencidas</small>
                    <strong>{overdueRows.length}</strong>
                  </div>
                </div>
              </section>
          )}

          <section className="panel prestamos-crono-tabla">
            <div className="prestamos-tabla-encabezado">
              <h3>
                {view === 'schedule'
                    ? 'Detalle de cuotas'
                    : 'Primeras cuotas'}
              </h3>

              <span>
              TEA {formatRate(selectedLoan.annualRate)}
            </span>
            </div>

            <ScheduleTable
                rows={
                  view === 'schedule'
                      ? schedule
                      : schedule.slice(0, 5)
                }
                judicial={selectedLoan.status === 'JUDICIAL'}
                canPay={isAdvisor && isLoanPayableStatus(selectedLoan.status)}
                onPay={startPayment}
            />

            <div className="prestamos-crono-pie">
            <span>
              Mostrando{' '}
              {view === 'schedule'
                  ? schedule.length
                  : Math.min(schedule.length, 5)}
              {' '}de {schedule.length} cuotas
            </span>

              <span>
              Total programado:{' '}
                <strong>{money(totalScheduled)}</strong>
            </span>
            </div>

            {view === 'detail' && (
                <div className="prestamos-crono-ver-todo">
                  <button
                      type="button"
                      className="prestamos-btn-outline"
                      onClick={() => setView('schedule')}
                  >
                    Ver cronograma completo →
                  </button>
                </div>
            )}
          </section>

          <CronogramaImprimible
              loan={selectedLoan}
              rows={schedule}
          />


          {contractOpen && (
              <ContratoPrestamo
                  key={selectedLoan.id}
                  loan={selectedLoan}
                  rows={schedule}
                  onClose={() => setContractOpen(false)}
              />
          )}
        </div>
    );
  }

  // PANTALLA PRINCIPAL
  return (
      <div className="page-loans prestamos-nuevo">
        <section className="panel prestamos-panel-principal">
          <header className="prestamos-main-header">
            <div className="prestamos-main-title">
            <span
                className="prestamos-main-icon"
                aria-hidden="true"
            >
              ▤
            </span>

              <div>
                <h3>Préstamos registrados</h3>

                <p>
                  {isAdmin
                      ? 'Todas las agencias'
                      : me.agency}
                </p>
              </div>
            </div>

            <div className="prestamos-main-actions">
              {isAdvisor && (
                  <>
                    <button
                        type="button"
                        className="prestamos-btn-outline"
                        onClick={() => setShowNationalSearch(true)}
                    >
                      Consultar DNI
                    </button>
                    <button
                        type="button"
                        className="prestamos-btn-outline"
                        onClick={goToClients}
                    >
                      Registrar RUC 10 / 20 →
                    </button>
                    <button
                        type="button"
                        className="prestamos-btn-primary"
                        onClick={() => void newLoan()}
                    >
                      + Otorgar préstamo
                    </button>
                  </>
              )}
            </div>
          </header>

          {/* FILTROS CON EL MISMO DISEÑO DE CLIENTES */}
          <div className="prestamos-simple-filters">
            <label className="prestamos-field prestamos-field-name">
              Nombre o razón social

              <input
                  type="text"
                  value={nameQuery}
                  placeholder="Nombre del cliente o empresa"
                  onChange={event =>
                      setNameQuery(event.target.value)
                  }
              />
            </label>

            <label className="prestamos-field">
              DNI o RUC

              <input
                  type="text"
                  inputMode="numeric"
                  maxLength={11}
                  value={documentQuery}
                  placeholder="8 u 11 dígitos"
                  onChange={event => {
                    const value = event.target.value;

                    if (/^\d{0,11}$/.test(value)) {
                      setDocumentQuery(value);
                    }
                  }}
              />
            </label>

            <label className="prestamos-field">
              Tipo de documento

              <select
                  value={documentFilter}
                  onChange={event =>
                      setDocumentFilter(
                          event.target.value as DocumentFilter
                      )
                  }
              >
                <option value="all">Todos</option>
                <option value="DNI">DNI</option>
                <option value="RUC10">RUC 10</option>
                <option value="RUC20">RUC 20</option>
              </select>
            </label>

            <label className="prestamos-field">
              Cartera

              <select
                  value={loanListFilter}
                  onChange={event =>
                      setLoanListFilter(
                          event.target.value as LoanListFilter
                      )
                  }
              >
                <option value="DEFAULT">Cartera actual</option>
                <option value="MOROSO">Morosos</option>
                <option value="VIGENTE_MES">Vigente este mes</option>
                <option value="PAGADO">Pagados</option>
                <option value="JUDICIAL">Judiciales</option>
              </select>
            </label>

            {isAdmin && (
                <label className="prestamos-field">
                  Agencia

                  <select
                      value={agencyId}
                      onChange={event =>
                          setAgencyId(event.target.value)
                      }
                  >
                    <option value="">
                      Todas las agencias
                    </option>

                    {agencies.map(agency => (
                        <option
                            key={agency.id}
                            value={agency.id}
                        >
                          {agency.name}
                        </option>
                    ))}
                  </select>
                </label>
            )}

            <div className="prestamos-filter-action">
              <button
                  type="button"
                  className="prestamos-clear"
                  onClick={clearFilters}
              >
                Limpiar filtros
              </button>
            </div>
          </div>

          <div className="prestamos-list-heading">
            <h4>Listado de préstamos</h4>

            <span className="prestamos-counter">
            {loading
                ? 'Cargando…'
                : `${visible.length} ${
                    visible.length === 1
                        ? 'préstamo'
                        : 'préstamos'
                }`}
          </span>
          </div>

          {visibleLoanLegendItems.length > 0 && (
            <div className="prestamos-leyenda-colores" aria-label="Estados presentes en el listado">
              {visibleLoanLegendItems.map(item => <span key={item.key}><i className={item.className} /> {item.label}</span>)}
            </div>
          )}

          <div className="prestamos-table-scroll">
            <table className="prestamos-table">
              <thead>
              <tr>
                <th>N.° Préstamo</th>
                <th>Cliente</th>
                <th>Documento</th>
                {showAgencyColumn && <th>Sede</th>}
                <th>Total por pagar</th>
                <th>Cuotas</th>
                <th>Alerta de cuotas</th>
                <th>Acción</th>
              </tr>
              </thead>

              <tbody>
              {loading ? (
                  <SkeletonRows
                      columns={showAgencyColumn ? 8 : 7}
                      rows={4}
                  />
              ) : visible.length ? (
                  visible.map(loan => {
                    const identity = loanIdentity(loan);

                    return (
                        <tr key={loan.id}>
                          <td className="prestamos-code">
                            {loanCode(loan.id)}
                          </td>

                          <td className="prestamos-client">
                            {identity.name}
                          </td>

                          <td>
                            <strong className="prestamos-document">
                              {identity.document}
                            </strong>

                            {identity.isRuc && (
                                <small className="prestamos-document-extra">
                                  DNI responsable:{' '}
                                  {identity.responsibleDni}
                                </small>
                            )}
                          </td>

                          {showAgencyColumn && (
                              <td>{loan.agency}</td>
                          )}

                          <td className="prestamos-total">
                            <strong>{money(loan.totalOutstanding ?? 0)}</strong>
                          </td>

                          <td>{loan.installments}</td>

                          <td>
                            <span className={`prestamos-alerta-cuotas ${loanAlertClass(loan)}`}>
                              {loanAlertText(loan)}
                              {loan.status === 'JUDICIAL'
                                ? (loan.maxOverdueDays ? ` · ${loan.maxOverdueDays} días` : '')
                                : loan.overdueInstallmentCount
                                ? ` · ${loan.overdueInstallmentCount} atrasada${loan.overdueInstallmentCount === 1 ? '' : 's'}`
                                : ''}
                            </span>
                          </td>

                          <td>
                            {(!isAdmin && loan.agencyId != null && Number(loan.agencyId) !== Number(me.agencyId)) ? (
                                <button type="button" className="prestamos-cronograma-btn" disabled title="Pertenece a otra sede">
                                  Otra sede
                                </button>
                            ) : (
                                <button
                                    type="button"
                                    className="prestamos-cronograma-btn"
                                    disabled={loanLoading}
                                    onClick={() => void openLoan(loan, 'schedule')}
                                >
                                  Cronograma
                                </button>
                            )}
                          </td>
                        </tr>
                    );
                  })
              ) : (
                  <tr>
                    <td
                        colSpan={showAgencyColumn ? 8 : 7}
                        className="prestamos-empty"
                    >
                      No se encontraron préstamos con
                      los filtros seleccionados.
                    </td>
                  </tr>
              )}
              </tbody>
            </table>
          </div>

          <div className="prestamos-list-footer">
            Mostrando {visible.length} de{' '}
            {loans.length} préstamos
          </div>
        </section>

        {/* CONSULTA NACIONAL */}
        {showNationalSearch && (
            <Modal
                title="Consultar cliente"
                modalClassName="prestamos-consulta-modal"
                close={() =>
                    setShowNationalSearch(false)
                }
            >
              <div className="prestamos-consulta-content">
                <NationalClientSearch
                    initialDni={initialDni}
                    canGrantLoans={isAdvisor}
                    onRequestLoan={requestLoanFromNational}
                    onRegisterNew={() => {
                      setShowNationalSearch(false);
                      goToClients();
                    }}
                />
              </div>
            </Modal>
        )}

        {/* OTORGAR PRÉSTAMO */}
        {create && (
            <Modal
                title={
                  evaluation
                      ? 'Propuesta de préstamo'
                      : 'Evaluar préstamo'
                }
                modalClassName={
                  evaluation
                      ? 'loan-offer-modal'
                      : undefined
                }
                close={closeLoanForm}
            >
              {evaluation ? (
                  <div className="loan-offer-layout">
                    <div className="loan-offer-scroll">
                      <div className="loan-offer-intro">
                  <span className="confirmation-step">
                    PASO 2 DE 2 · PROPUESTA
                  </span>

                        <p>
                          Revisa las condiciones y explica
                          el cronograma al cliente antes de
                          registrar el préstamo.
                        </p>
                      </div>

                      <section className="loan-offer-borrower">
                        <span>PRESTATARIO</span>

                        <strong>
                          {evaluation.result.borrowerName}
                        </strong>

                        <div className="loan-offer-borrower-facts">
                    <span>
                      {evaluation.result.documentType}
                      {' '}
                      {evaluation.result.borrowerDocument}
                    </span>

                          <span>
                      DNI responsable:{' '}
                            {evaluation.result.responsibleDni}
                    </span>
                        </div>
                      </section>

                      <div className="loan-offer-highlights">
                        <div>
                          <small>Capital solicitado</small>
                          <strong>
                            {money(evaluation.result.principal)}
                          </strong>
                        </div>

                        <div>
                          <small>Primera cuota</small>
                          <strong>
                            {money(
                                evaluation.result.monthlyPaymentEstimate
                            )}
                          </strong>
                        </div>

                        <div className="loan-offer-total">
                          <small>Total a pagar</small>
                          <strong>
                            {money(
                                evaluation.result.totalPaymentEstimate
                            )}
                          </strong>
                        </div>
                      </div>

                      <div className="loan-offer-meta">
                  <span>
                    {evaluation.result.installments}
                    {' '}cuotas de 30 días
                  </span>

                        <span>
                    TEA{' '}
                          {formatRate(
                              evaluation.result.annualRate
                          )}
                  </span>

                        <span>
                    Sede: {evaluation.result.agency}
                  </span>
                      </div>

                      <section className="loan-offer-schedule">
                        <div className="loan-proposal-heading">
                          <b>Cronograma propuesto</b>

                          <small>
                            Fecha de evaluación:{' '}
                            {evaluation.result.quoteDate}
                          </small>
                        </div>

                        <div className="prestamos-table-scroll">
                          <table className="loan-proposal-table">
                            <thead>
                            <tr>
                              <th>Cuota</th>
                              <th>Vencimiento</th>
                              <th>Capital</th>
                              <th>Interés</th>
                              <th>Total</th>
                            </tr>
                            </thead>

                            <tbody>
                            {evaluation.result.schedulePreview.map(
                                row => (
                                    <tr key={row.number}>
                                      <td>{row.number}</td>
                                      <td>{formatDate(row.dueDate)}</td>
                                      <td>{money(row.principal)}</td>
                                      <td>{money(row.interest)}</td>
                                      <td>
                                        <b>{money(row.total)}</b>
                                      </td>
                                    </tr>
                                )
                            )}
                            </tbody>
                          </table>
                        </div>

                        <div className="loan-proposal-mobile-cards">
                          {evaluation.result.schedulePreview.map(
                              row => (
                                  <article
                                      key={row.number}
                                      className="loan-proposal-installment"
                                  >
                                    <div className="loan-proposal-installment-title">
                                      <strong>
                                        Cuota {row.number}
                                      </strong>

                                      <span>
                              Vence {formatDate(row.dueDate)}
                            </span>
                                    </div>

                                    <div className="loan-proposal-installment-values">
                            <span>
                              Capital
                              <b>{money(row.principal)}</b>
                            </span>

                                      <span>
                              Interés
                              <b>{money(row.interest)}</b>
                            </span>

                                      <span className="loan-proposal-installment-total">
                              Total
                              <b>{money(row.total)}</b>
                            </span>
                                    </div>
                                  </article>
                              )
                          )}
                        </div>
                      </section>

                      <p className="loan-offer-note">
                        Esta es una propuesta y todavía no es
                        un préstamo registrado. La aceptación
                        del cliente no sustituye la firma
                        del contrato.
                      </p>
                    </div>

                    <div className="loan-offer-footer">
                      <label className="loan-client-acceptance">
                        <input
                            type="checkbox"
                            checked={clientAccepted}
                            disabled={confirmBusy}
                            onChange={event =>
                                setClientAccepted(
                                    event.target.checked
                                )
                            }
                        />

                        <span>
                    Confirmo que expliqué las cuotas,
                    el plazo y el total a pagar,
                    y que el cliente{' '}
                          <b>aceptó expresamente</b>{' '}
                          la propuesta.
                  </span>
                      </label>

                      <div className="loan-proposal-actions">
                        <button
                            type="button"
                            className="secondary"
                            disabled={confirmBusy}
                            onClick={() => {
                              setEvaluation(undefined);
                              setClientAccepted(false);
                            }}
                        >
                          Modificar
                        </button>

                        <button
                            type="button"
                            className="secondary loan-decline"
                            disabled={confirmBusy}
                            onClick={rejectProposal}
                        >
                          No acepta
                        </button>

                        <button
                            type="button"
                            className="primary"
                            disabled={
                                confirmBusy ||
                                !clientAccepted
                            }
                            onClick={() =>
                                void confirmLoan()
                            }
                        >
                          {confirmBusy
                              ? 'Registrando…'
                              : 'Aceptar y otorgar'}
                        </button>
                      </div>
                    </div>
                  </div>
              ) : (
                  <form
                      className="form-grid"
                      onSubmit={evaluate}
                  >
                    <div className="confirmation-step span">
                      PASO 1 DE 2 · EVALUACIÓN
                    </div>

                    {loanDocument && (
                        <div className="document-result span">
                  <span className="tag">
                    Documento verificado
                  </span>

                          <h4>
                            {loanDocument.borrowerName}
                          </h4>

                          <p>
                            {loanDocument.documentType}
                            {' '}
                            {loanDocument.documentNumber}
                            {' · '}
                            DNI responsable:{' '}
                            {loanDocument.responsibleDni}
                          </p>

                          {loanDocument.representativeName && (
                              <p>
                                Representante:{' '}
                                {loanDocument.representativeName}
                              </p>
                          )}
                        </div>
                    )}

                    <label className="span">
                      {loanDocument
                          ? 'DNI responsable'
                          : 'Cliente'}

                      <select
                          name="clientId"
                          disabled={Boolean(loanDocument)}
                          defaultValue={
                              prefilledClientId ??
                              selectedClientId ??
                              clients[0]?.id ??
                              ''
                          }
                          required
                      >
                        {clients.map(client => (
                            <option
                                key={client.id}
                                value={client.id}
                            >
                              {client.dni} · {client.names}
                              {' '}{client.surnames}
                            </option>
                        ))}
                      </select>
                    </label>

                    <label className="span">
                      Fecha del préstamo
                      <input
                          name="loanDate"
                          type="date"
                          value={loanDateInput}
                          max={todayInLimaIso()}
                          required
                          onChange={event => setLoanDateInput(event.target.value)}
                      />
                      <small>La fecha seleccionada será el inicio del cronograma y del cálculo de mora.</small>
                    </label>

                    <label>
                      Monto (S/)

                      <input
                          name="amount"
                          type="text"
                          inputMode="numeric"
                          autoComplete="off"
                          pattern="[0-9]+"
                          required
                          value={amountInput}
                          aria-invalid={Boolean(amountError)}
                          onChange={event => {
                            const value = event.target.value;

                            if (/^\d*$/.test(value)) {
                              setAmountInput(value);
                              setAmountError(
                                  value &&
                                  (
                                      Number(value) < 1 ||
                                      Number(value) > 10000
                                  )
                                      ? 'Monto entre S/ 1 y S/ 10,000.'
                                      : ''
                              );
                            }
                          }}
                      />

                      {amountError && (
                          <small
                              className="loan-amount-error"
                              role="alert"
                          >
                            {amountError}
                          </small>
                      )}
                    </label>

                    <label>
                      Número de cuotas

                      <input
                          name="installments"
                          type="text"
                          inputMode="numeric"
                          autoComplete="off"
                          pattern="[0-9]+"
                          required
                          value={installmentsInput}
                          aria-invalid={
                            Boolean(installmentsError)
                          }
                          onChange={event => {
                            const value = event.target.value;

                            if (/^\d*$/.test(value)) {
                              setInstallmentsInput(value);
                              setInstallmentsError(
                                  value &&
                                  (
                                      Number(value) < 1 ||
                                      Number(value) > 36
                                  )
                                      ? 'Entre 1 y 36 cuotas.'
                                      : ''
                              );
                            }
                          }}
                      />

                      {installmentsError && (
                          <small
                              className="loan-amount-error"
                              role="alert"
                          >
                            {installmentsError}
                          </small>
                      )}
                    </label>

                    <div className="form-actions span">
                      <button
                          type="button"
                          className="secondary"
                          onClick={closeLoanForm}
                      >
                        Cancelar
                      </button>

                      <button className="primary">
                        Evaluar solicitud
                      </button>
                    </div>
                  </form>
              )}
            </Modal>
        )}

        {createdLoanConfirmation && (
            <Modal
                title="Préstamo generado"
                modalClassName="loan-created-modal"
                close={() => setCreatedLoanConfirmation(null)}
            >
              <div className="loan-created-confirmation">
                <span className="loan-created-check" aria-hidden="true">✓</span>
                <h4>El préstamo se generó correctamente.</h4>
                <p>{loanCode(createdLoanConfirmation.id)} · {createdLoanConfirmation.client}</p>
                <button
                    type="button"
                    className="primary"
                    onClick={() => void acceptCreatedLoanConfirmation()}
                >
                  Aceptar y continuar
                </button>
              </div>
            </Modal>
        )}
      </div>
  );
}
