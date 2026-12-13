
import { useCallback, useEffect, useState, type FormEvent } from 'react';
import { api, money } from '../../api/api';
import type { Me } from '../../types/models';
import './Caja.css';

type MovementType = 'INCOME' | 'EXPENSE' | 'REPLENISHMENT' | 'INCIDENT';

type CashMovement = {
  id: number;
  type: MovementType;
  amount: number;
  description: string;
  createdAt: string;
};

type CashState = {
  agencyId: number;
  open: boolean;
  sessionId?: number;
  openedAt?: string;
  openingAmount?: number;
  balance: number;
  totalIncome: number;
  totalOutflow: number;
  movements: CashMovement[];
};

type CashHistory = {
  id: number;
  openedAt: string;
  openingAmount: number;
  closedAt: string | null;
  expectedAmount: number | null;
  countedAmount: number | null;
  differenceAmount: number | null;
  totalIncome: number;
  totalOutflow: number;
  status: 'OPEN' | 'CLOSED';
};

function moneyValue(value: number | string | null | undefined) {
  return money(value ?? 0);
}

function formatDate(value?: string | null) {
  if (!value) return '—';

  const date = new Date(value);

  return Number.isNaN(date.getTime())
      ? value
      : date.toLocaleString('es-PE', {
        dateStyle: 'short',
        timeStyle: 'short'
      });
}

function dateInputValue(date: Date) {
  const year = date.getFullYear();
  const month = String(date.getMonth() + 1).padStart(2, '0');
  const day = String(date.getDate()).padStart(2, '0');
  return `${year}-${month}-${day}`;
}

function getErrorMessage(error: unknown) {
  return error instanceof Error
      ? error.message
      : 'No se pudo realizar la operación.';
}


function parseDateInput(value: string) {
  if (!value) return new Date();
  const [year, month, day] = value.split('-').map(Number);
  return new Date(year, month - 1, day);
}

function formatDateInputLabel(value: string) {
  if (!value) return 'Seleccionar fecha';
  const date = parseDateInput(value);
  return date.toLocaleDateString('es-PE', {
    day: '2-digit',
    month: '2-digit',
    year: 'numeric'
  });
}

function CalendarDateField({
  label,
  value,
  onChange
}: {
  label: string;
  value: string;
  onChange: (value: string) => void;
}) {
  const [open, setOpen] = useState(false);
  const [visibleMonth, setVisibleMonth] = useState(() => {
    const date = parseDateInput(value);
    return new Date(date.getFullYear(), date.getMonth(), 1);
  });

  useEffect(() => {
    if (!open) return;
    const date = parseDateInput(value);
    setVisibleMonth(new Date(date.getFullYear(), date.getMonth(), 1));
  }, [open, value]);

  const year = visibleMonth.getFullYear();
  const month = visibleMonth.getMonth();
  const firstDay = new Date(year, month, 1).getDay();
  const mondayOffset = (firstDay + 6) % 7;
  const daysInMonth = new Date(year, month + 1, 0).getDate();
  const cells = [
    ...Array.from({ length: mondayOffset }, () => null),
    ...Array.from({ length: daysInMonth }, (_, index) => index + 1)
  ];
  while (cells.length % 7 !== 0) cells.push(null);

  const today = new Date();
  const todayValue = dateInputValue(today);
  const monthLabel = visibleMonth.toLocaleDateString('es-PE', {
    month: 'long',
    year: 'numeric'
  });

  function shiftMonth(amount: number) {
    setVisibleMonth(new Date(year, month + amount, 1));
  }

  return (
    <div className="caja-date-field">
      <span className="caja-date-label">{label}</span>
      <button
        type="button"
        className={`caja-date-trigger ${open ? 'active' : ''}`}
        aria-haspopup="dialog"
        aria-expanded={open}
        onClick={() => setOpen(current => !current)}
      >
        <span>{formatDateInputLabel(value)}</span>
        <svg viewBox="0 0 24 24" aria-hidden="true">
          <rect x="3.5" y="5" width="17" height="15" rx="2" />
          <path d="M7.5 3.5v3M16.5 3.5v3M3.5 9h17" />
          <path d="M7.5 12.5h2M12 12.5h2M7.5 16h2" />
        </svg>
      </button>

      {open && (
        <>
          <button
            type="button"
            className="caja-date-dismiss"
            aria-label="Cerrar calendario"
            onClick={() => setOpen(false)}
          />
          <div className="caja-date-popover" role="dialog" aria-label={`Calendario: ${label}`}>
            <div className="caja-date-calendar-head">
              <button type="button" aria-label="Mes anterior" onClick={() => shiftMonth(-1)}>‹</button>
              <strong>{monthLabel}</strong>
              <button type="button" aria-label="Mes siguiente" onClick={() => shiftMonth(1)}>›</button>
            </div>
            <div className="caja-date-weekdays">
              {['Lu', 'Ma', 'Mi', 'Ju', 'Vi', 'Sá', 'Do'].map(day => (
                <span key={day}>{day}</span>
              ))}
            </div>
            <div className="caja-date-days">
              {cells.map((day, index) => {
                if (day === null) {
                  return <span className="empty" key={`empty-${index}`} />;
                }
                const dayValue = `${year}-${String(month + 1).padStart(2, '0')}-${String(day).padStart(2, '0')}`;
                const selected = dayValue === value;
                const isToday = dayValue === todayValue;
                return (
                  <button
                    type="button"
                    key={dayValue}
                    className={`${selected ? 'selected' : ''} ${isToday ? 'today' : ''}`}
                    aria-pressed={selected}
                    onClick={() => {
                      onChange(dayValue);
                      setOpen(false);
                    }}
                  >
                    {day}
                  </button>
                );
              })}
            </div>
            <div className="caja-date-calendar-footer">
              <button
                type="button"
                onClick={() => {
                  onChange(todayValue);
                  setOpen(false);
                }}
              >
                Hoy
              </button>
              <button type="button" onClick={() => setOpen(false)}>Listo</button>
            </div>
          </div>
        </>
      )}
    </div>
  );
}

export function Caja({ me }: { me: Me }) {
  const [cash, setCash] = useState<CashState | null>(null);
  const [history, setHistory] = useState<CashHistory[]>([]);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');


  const [showClose, setShowClose] = useState(false);
  const [showHistory, setShowHistory] = useState(false);
  const today = new Date();
  const weekAgo = new Date();
  weekAgo.setDate(today.getDate() - 7);
  const [historyFrom, setHistoryFrom] = useState(dateInputValue(weekAgo));
  const [historyTo, setHistoryTo] = useState(dateInputValue(today));
  const [appliedHistoryRange, setAppliedHistoryRange] = useState({
    from: dateInputValue(weekAgo),
    to: dateInputValue(today)
  });

  const isAdvisor = me.role === 'ADVISOR';

  const filteredHistory = history.filter((session: CashHistory) => {
    const opened = new Date(session.openedAt);
    if (Number.isNaN(opened.getTime())) return false;

    const from = appliedHistoryRange.from
      ? new Date(`${appliedHistoryRange.from}T00:00:00`)
      : null;
    const to = appliedHistoryRange.to
      ? new Date(`${appliedHistoryRange.to}T23:59:59.999`)
      : null;

    return (!from || opened >= from) && (!to || opened <= to);
  });

  const latestSession = [...history].sort(
    (a, b) => new Date(b.openedAt).getTime() - new Date(a.openedAt).getTime()
  )[0];

  const refresh = useCallback(async () => {

  if (!isAdvisor) {
      setLoading(false);
      return;
    }

    try {
      const [state, sessions] = await Promise.all([
        api<CashState>('/cash'),
        api<CashHistory[]>('/cash/history')
      ]);

      setCash(state);
      setHistory(sessions);
      setError('');
    } catch (err) {
      setError(getErrorMessage(err));
    } finally {
      setLoading(false);
    }
  }, [isAdvisor]);

  useEffect(() => {
    void refresh();
  }, [refresh]);

  async function runAction(
      path: string,
      payload: object,
      successMessage: string
  ) {
    if (busy) return;

    setBusy(true);
    setError('');
    setMessage('');

    try {
      const state = await api<CashState>(path, {
        method: 'POST',
        body: JSON.stringify(payload)
      });

      setCash(state);
      setMessage(successMessage);

      try {
        const sessions = await api<CashHistory[]>('/cash/history');
        setHistory(sessions);
      } catch {
        setMessage(
            `${successMessage} No se pudo actualizar el historial; usa Actualizar.`
        );
      }

      return true;
    } catch (err) {
      setError(getErrorMessage(err));
      return false;
    } finally {
      setBusy(false);
    }
  }

  async function openCash(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();

    // El backend asigna S/ 50,000 en la primera apertura o traslada
    // el saldo final calculado automáticamente en el cierre anterior.
    const success = await runAction(
        '/cash/open',
        {},
        'Caja abierta correctamente. Se recuperó el saldo correspondiente a la sede.'
    );

    if (success) {
      setShowClose(false);
    }
  }


  async function closeCash() {
    const success = await runAction(
        '/cash/close',
        {},
        `Caja cerrada automáticamente. Saldo trasladado: ${moneyValue(cash?.balance)}.`
    );

    if (success) {
      setShowClose(false);
    }
  }

  function openHistoryModal() {
    const now = new Date();
    const from = new Date();
    from.setDate(now.getDate() - 7);
    const fromValue = dateInputValue(from);
    const toValue = dateInputValue(now);
    setHistoryFrom(fromValue);
    setHistoryTo(toValue);
    setAppliedHistoryRange({ from: fromValue, to: toValue });
    setShowHistory(true);
  }

  function clearHistoryFilters() {
    setHistoryFrom('');
    setHistoryTo('');
    setAppliedHistoryRange({ from: '', to: '' });
  }


  if (!isAdvisor) {
    return (
        <div className="caja-real">
          <section className="caja-real-panel">
            <h3>Control de caja</h3>
            <p>
              La caja está administrada por los asesores de cada agencia.
              Tu usuario no tiene acceso a operaciones de caja.
            </p>
          </section>
        </div>
    );
  }

  return (
      <div className="caja-real">
        <section className="caja-real-heading">
          <div>
            <h3>Control de caja</h3>
            <p>{me.agency} · Gestión de caja de la sucursal</p>
          </div>

          <button
              className="caja-real-outline"
              type="button"
              disabled={busy || loading}
              onClick={() => void refresh()}
          >
            Actualizar
          </button>
        </section>

        {error && (
            <div className="caja-real-error" role="alert">
              {error}
            </div>
        )}

        {message && (
            <div className="caja-real-message" role="status">
              {message}
            </div>
        )}

        {loading ? (
            <section className="caja-real-panel">
              Cargando información de caja…
            </section>
        ) : cash ? (
            <>
              <section className="caja-real-cards">
                <article className="caja-real-card">
                  <small>Estado de caja</small>
                  <strong className={cash.open ? 'open' : 'closed'}>
                    {cash.open ? 'Abierta' : 'Cerrada'}
                  </strong>
                  <p>
                    {cash.open
                        ? `Abierta el ${formatDate(cash.openedAt)}`
                        : latestSession?.closedAt
                            ? `Último cierre: ${formatDate(latestSession.closedAt)}`
                            : 'Primera apertura pendiente'}
                  </p>
                </article>

                <article className="caja-real-card">
                  <small>{cash.open ? 'Saldo disponible' : 'Saldo para próxima apertura'}</small>
                  <strong>{moneyValue(cash.balance)}</strong>
                  <p>
                    {cash.open
                        ? 'Efectivo calculado por el sistema'
                        : cash.sessionId
                            ? 'Se trasladará a la siguiente jornada'
                            : 'Fondo inicial de S/ 50,000.00'}
                  </p>
                </article>

                <article className="caja-real-card">
                  <small>Ingresos de la sesión</small>
                  <strong className="caja-real-positive">
                    + {moneyValue(cash.totalIncome)}
                  </strong>
                  <p>Pagos y reposiciones registrados</p>
                </article>

                <article className="caja-real-card">
                  <small>Salidas de la sesión</small>
                  <strong className="caja-real-negative">
                    − {moneyValue(cash.totalOutflow)}
                  </strong>
                  <p>Préstamos y gastos registrados</p>
                </article>
              </section>

              <section className="caja-real-actions">
                {!cash.open ? (
                  <form className="caja-real-action-card primary" onSubmit={openCash}>
                    <span className="caja-real-action-icon" aria-hidden="true">▣</span>
                    <span className="caja-real-action-label">Apertura de caja</span>
                    <button type="submit" aria-label="Abrir caja" disabled={busy}>
                      {busy ? 'Abriendo…' : 'Abrir caja'} <span aria-hidden="true">›</span>
                    </button>
                  </form>
                ) : (
                  <button
                    type="button"
                    className="caja-real-action-card close-action"
                    disabled={busy}
                    onClick={() => setShowClose(true)}
                  >
                    <span className="caja-real-action-icon" aria-hidden="true">▣</span>
                    <span className="caja-real-action-label">Cerrar caja</span>
                    <span className="caja-real-action-arrow" aria-hidden="true">›</span>
                  </button>
                )}

                <button
                  type="button"
                  className="caja-real-action-card history-action"
                  onClick={openHistoryModal}
                >
                  <span className="caja-real-action-icon" aria-hidden="true">↻</span>
                  <span className="caja-real-action-label">Historial de caja</span>
                  <span className="caja-real-action-arrow" aria-hidden="true">›</span>
                </button>
              </section>
            </>
        ) : (
            <section className="caja-real-panel">
              No se pudo obtener el estado de Caja.
              Comprueba la conexión con el backend y pulsa Actualizar.
            </section>
        )}

        {showHistory && (
          <div className="caja-real-modal-backdrop" role="presentation" onMouseDown={event => {
            if (event.target === event.currentTarget) { setShowHistory(false); clearHistoryFilters(); }
          }}>
            <section className="caja-real-modal caja-real-history-modal" role="dialog" aria-modal="true" aria-labelledby="caja-history-title">
              <div className="caja-real-modal-head">
                <div className="caja-real-modal-title">
                  <span className="caja-real-modal-icon">↻</span>
                  <h3 id="caja-history-title">Historial de caja</h3>
                </div>
                <button type="button" className="caja-real-modal-x" aria-label="Cerrar historial" onClick={() => { setShowHistory(false); clearHistoryFilters(); }}>×</button>
              </div>

              <div className="caja-real-history-filters">
                <CalendarDateField label="Desde" value={historyFrom} onChange={setHistoryFrom} />
                <CalendarDateField label="Hasta" value={historyTo} onChange={setHistoryTo} />
                <div className="caja-real-history-filter-actions">
                  <button type="button" className="caja-real-primary" onClick={() => setAppliedHistoryRange({ from: historyFrom, to: historyTo })}>Buscar</button>
                  <button type="button" className="caja-real-clear-filter" onClick={clearHistoryFilters}>Limpiar filtros</button>
                </div>
              </div>

              <div className="caja-real-table-wrap caja-real-history-table-wrap">
                <table className="caja-real-table caja-real-history-table">
                  <thead><tr>
                    <th>Sesión</th><th>Apertura</th><th>Cierre</th><th>Saldo inicial</th>
                    <th>Ingresos</th><th>Salidas</th><th>Saldo final</th><th>Estado</th>
                  </tr></thead>
                  <tbody>
                    {filteredHistory.length ? filteredHistory.map(session => (
                      <tr key={session.id}>
                        <td><strong>N.° {session.id}</strong></td>
                        <td>{formatDate(session.openedAt)}</td>
                        <td>{formatDate(session.closedAt)}</td>
                        <td>{moneyValue(session.openingAmount)}</td>
                        <td className="caja-real-positive">{moneyValue(session.totalIncome)}</td>
                        <td className="caja-real-negative">{moneyValue(session.totalOutflow)}</td>
                        <td><strong>{moneyValue(session.expectedAmount ?? session.countedAmount ?? session.openingAmount)}</strong></td>
                        <td><span className={`caja-real-state ${session.status === 'OPEN' ? 'open' : 'closed'}`}>{session.status === 'OPEN' ? 'Abierta' : 'Cerrada'}</span></td>
                      </tr>
                    )) : (
                      <tr><td colSpan={8} className="caja-real-empty">No hay sesiones en el rango seleccionado.</td></tr>
                    )}
                  </tbody>
                </table>
              </div>
              <div className="caja-real-modal-footer">
                <span>{filteredHistory.length} sesiones encontradas</span>
                <button type="button" className="caja-real-outline" onClick={() => { setShowHistory(false); clearHistoryFilters(); }}>Cerrar</button>
              </div>
            </section>
          </div>
        )}

        {showClose && cash?.open && (
          <div className="caja-real-modal-backdrop" role="presentation" onMouseDown={event => {
            if (event.target === event.currentTarget && !busy) setShowClose(false);
          }}>
            <section className="caja-real-modal caja-real-close-modal" role="dialog" aria-modal="true" aria-labelledby="caja-close-title">
              <div className="caja-real-modal-head">
                <div className="caja-real-modal-title">
                  <span className="caja-real-modal-icon">▣</span>
                  <h3 id="caja-close-title">Cerrar caja</h3>
                </div>
                <button type="button" className="caja-real-modal-x" aria-label="Cerrar ventana" disabled={busy} onClick={() => setShowClose(false)}>×</button>
              </div>
              <p className="caja-real-modal-subtitle">Confirma el cierre de la sesión actual.</p>

              <div className="caja-real-close-summary">
                <article className="balance"><small>Saldo actual</small><strong>{moneyValue(cash.balance)}</strong></article>
                <article className="income"><small>Ingresos</small><strong>{moneyValue(cash.totalIncome)}</strong></article>
                <article className="outflow"><small>Salidas</small><strong>{moneyValue(cash.totalOutflow)}</strong></article>
              </div>

              <div className="caja-real-close-notice">
                <span>i</span>
                <p>Al confirmar, se cerrará la sesión actual y el saldo se trasladará a la siguiente apertura.</p>
              </div>

              <div className="caja-real-modal-actions">
                <button type="button" className="caja-real-outline" disabled={busy} onClick={() => setShowClose(false)}>Cancelar</button>
                <button type="button" className="caja-real-primary" disabled={busy} onClick={() => void closeCash()}>{busy ? 'Cerrando…' : 'Confirmar cierre'}</button>
              </div>
            </section>
          </div>
        )}
      </div>
  );
}
