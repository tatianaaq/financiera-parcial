package pe.financiera.prestamos;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.*;

/**
 * Caja por sucursal. El fondo inicial se asigna una sola vez (S/ 50,000).
 * El cierre calcula el saldo automáticamente a partir de los movimientos;
 * la siguiente sesión hereda ese saldo calculado, sin volver a cargar el fondo.
 */
@RestController
@RequestMapping("/api/cash")
class CashController {
 private static final BigDecimal INITIAL_FUND = new BigDecimal("50000.00");
 private static final BigDecimal ZERO = new BigDecimal("0.00");

 private final JdbcTemplate jdbc;
 private final UserRepository users;

 CashController(JdbcTemplate jdbc, UserRepository users) {
  this.jdbc = jdbc;
  this.users = users;
 }

 // Se conserva el campo amount por compatibilidad con clientes antiguos; ya no se utiliza.
 record OpenInput(BigDecimal amount) {}

 private AppUser user(Authentication auth) {
  AppUser u = users.findByUsername(auth.getName())
    .orElseThrow(() -> new AccessDeniedException("Usuario no encontrado"));
  if (!u.enabled || !"ADVISOR".equals(u.role) || u.agency == null || !u.agency.enabled) {
   throw new AccessDeniedException("Caja: se requiere un asesor de una sucursal habilitada.");
  }
  return u;
 }

 private void lockAgency(AppUser u) {
  jdbc.queryForObject(
    "SELECT id FROM agencies WHERE id=? AND enabled=true FOR UPDATE",
    Long.class, u.agency.id
  );
 }

 private Long openSession(Long agencyId) {
  List<Long> ids = jdbc.queryForList(
    "SELECT id FROM cash_sessions WHERE agency_id=? AND status='OPEN' FOR UPDATE",
    Long.class, agencyId
  );
  if (ids.isEmpty()) throw new IllegalArgumentException("No existe una caja abierta en esta sucursal.");
  return ids.get(0);
 }

 private BigDecimal positive(BigDecimal value, boolean zeroAllowed) {
  if (value == null || value.scale() > 2
    || value.signum() < (zeroAllowed ? 0 : 1)
    || value.compareTo(new BigDecimal("999999999.99")) > 0) {
   throw new IllegalArgumentException("El monto debe ser válido, positivo y tener como máximo dos decimales.");
  }
  return value.setScale(2);
 }

 private BigDecimal balance(Long sessionId) {
  BigDecimal bal = jdbc.queryForObject("""
    SELECT opening_amount + coalesce((
      SELECT sum(CASE
        WHEN movement_type IN ('INCOME','REPLENISHMENT') THEN amount
        WHEN movement_type='EXPENSE' THEN -amount
        ELSE 0 END)
      FROM cash_movements WHERE session_id=s.id
    ),0)
    FROM cash_sessions s WHERE s.id=?
    """, BigDecimal.class, sessionId);
  return Objects.requireNonNull(bal);
 }

 /**
  * Detecta si la sucursal ya recibió capital o tuvo operaciones monetarias.
  * Se revisan todas las sesiones, no solo los movimientos de la sesión actual:
  * así un saldo real de cero nunca provoca una segunda entrega de S/ 50,000.
  * Los incidentes no cuentan porque no modifican el dinero.
  */
 private boolean hasFundHistory(Long agencyId) {
  Long count = jdbc.queryForObject("""
    SELECT
      (SELECT count(*)
       FROM cash_sessions
       WHERE agency_id=?
         AND (coalesce(opening_amount, 0) > 0
           OR coalesce(expected_amount, 0) > 0
           OR coalesce(counted_amount, 0) > 0))
      +
      (SELECT count(*)
       FROM cash_movements m
       JOIN cash_sessions s ON s.id=m.session_id
       WHERE s.agency_id=?
         AND m.movement_type IN ('INCOME','EXPENSE','REPLENISHMENT')
         AND coalesce(m.amount, 0) > 0)
    """, Long.class, agencyId, agencyId);
  return count != null && count > 0;
 }

 /**
  * Recupera una sesión abierta que quedó creada con S/ 0 antes de inicializar
  * el fondo de la sucursal. Solo la corrige cuando no existe ningún registro
  * histórico que demuestre que la sede ya recibió o movió dinero.
  */
 private void initializeOpenSessionIfNeeded(Long agencyId) {
  List<Map<String,Object>> active = jdbc.queryForList("""
    SELECT id, coalesce(opening_amount, 0) AS "openingAmount"
    FROM cash_sessions
    WHERE agency_id=? AND status='OPEN'
    ORDER BY id DESC
    LIMIT 1
    FOR UPDATE
    """, agencyId);

  if (active.isEmpty()) return;

  Map<String,Object> session = active.get(0);
  Long sessionId = ((Number) session.get("id")).longValue();
  BigDecimal opening = (BigDecimal) session.get("openingAmount");

  if (opening != null
      && opening.compareTo(ZERO) == 0
      && !hasFundHistory(agencyId)) {
   jdbc.update("""
     UPDATE cash_sessions
     SET opening_amount=?
     WHERE id=? AND agency_id=? AND status='OPEN'
       AND coalesce(opening_amount, 0)=0
     """, INITIAL_FUND, sessionId, agencyId);
  }
 }

 private BigDecimal carriedBalance(Long agencyId) {
  List<BigDecimal> values = jdbc.queryForList("""
    SELECT coalesce(expected_amount, counted_amount, opening_amount)
    FROM cash_sessions
    WHERE agency_id=? AND status='CLOSED'
    ORDER BY closed_at DESC, id DESC
    LIMIT 1
    """, BigDecimal.class, agencyId);

  // Si nunca hubo movimientos financieros y el último saldo guardado es cero,
  // se considera una sesión antigua creada antes de inicializar el fondo.
  // En ese único caso se asigna el capital inicial pendiente de S/ 50,000.
  // Si existen movimientos reales, incluso si dejaron el saldo en cero,
  // se conserva el saldo calculado y NO se vuelve a entregar capital.
  if (values.isEmpty()) return INITIAL_FUND;

  BigDecimal lastBalance = values.get(0) == null ? ZERO : values.get(0);
  if (lastBalance.compareTo(ZERO) == 0 && !hasFundHistory(agencyId)) {
   return INITIAL_FUND;
  }
  return lastBalance;
 }

 private Map<String,Object> sessionView(Long agencyId, Map<String,Object> out, Map<String,Object> session, boolean open) {
  Long id = ((Number) session.get("id")).longValue();
  BigDecimal opening = (BigDecimal) session.get("openingAmount");
  BigDecimal currentBalance = open ? balance(id) : (BigDecimal) session.get("expectedAmount");
  if (currentBalance == null) currentBalance = (BigDecimal) session.get("countedAmount");
  if (currentBalance == null) currentBalance = opening;

  List<Map<String,Object>> movements = jdbc.queryForList("""
    SELECT id, movement_type AS "type", amount, description, created_at AS "createdAt"
    FROM cash_movements WHERE session_id=? ORDER BY id DESC
    """, id);

  BigDecimal income = BigDecimal.ZERO;
  BigDecimal outflow = BigDecimal.ZERO;
  for (Map<String,Object> movement : movements) {
   String type = String.valueOf(movement.get("type"));
   BigDecimal amount = (BigDecimal) movement.get("amount");
   if ("INCOME".equals(type) || "REPLENISHMENT".equals(type)) income = income.add(amount);
   if ("EXPENSE".equals(type)) outflow = outflow.add(amount);
  }

  out.put("agencyId", agencyId);
  out.put("open", open);
  out.put("sessionId", id);
  out.put("openedAt", session.get("openedAt"));
  out.put("openingAmount", opening);
  out.put("balance", currentBalance);
  out.put("totalIncome", income);
  out.put("totalOutflow", outflow);
  out.put("movements", movements);
  return out;
 }

 private Map<String,Object> state(Long agencyId) {
  Map<String,Object> out = new LinkedHashMap<>();
  List<Map<String,Object>> active = jdbc.queryForList("""
    SELECT id, opened_at AS "openedAt", opening_amount AS "openingAmount",
           expected_amount AS "expectedAmount", counted_amount AS "countedAmount"
    FROM cash_sessions WHERE agency_id=? AND status='OPEN'
    ORDER BY id DESC LIMIT 1
    """, agencyId);

  if (!active.isEmpty()) return sessionView(agencyId, out, active.get(0), true);

  List<Map<String,Object>> last = jdbc.queryForList("""
    SELECT id, opened_at AS "openedAt", opening_amount AS "openingAmount",
           expected_amount AS "expectedAmount", counted_amount AS "countedAmount"
    FROM cash_sessions WHERE agency_id=? AND status='CLOSED'
    ORDER BY closed_at DESC, id DESC LIMIT 1
    """, agencyId);

  if (!last.isEmpty()) return sessionView(agencyId, out, last.get(0), false);

  out.put("agencyId", agencyId);
  out.put("open", false);
  out.put("balance", INITIAL_FUND);
  out.put("openingAmount", INITIAL_FUND);
  out.put("totalIncome", BigDecimal.ZERO);
  out.put("totalOutflow", BigDecimal.ZERO);
  out.put("movements", List.of());
  return out;
 }

 @GetMapping
 @Transactional
 Map<String,Object> get(Authentication auth) {
  AppUser u = user(auth);
  // La fila de la sucursal serializa esta inicialización para que dos consultas
  // simultáneas no puedan cargar el capital inicial más de una vez.
  lockAgency(u);
  initializeOpenSessionIfNeeded(u.agency.id);
  return state(u.agency.id);
 }

 @GetMapping("/history")
 @Transactional(readOnly=true)
 List<Map<String,Object>> history(Authentication auth) {
  AppUser u = user(auth);
  return jdbc.queryForList("""
    SELECT s.id, s.opened_at AS "openedAt", s.opening_amount AS "openingAmount",
           s.closed_at AS "closedAt",
           CASE WHEN s.status='OPEN'
             THEN s.opening_amount + coalesce(sum(CASE
               WHEN m.movement_type IN ('INCOME','REPLENISHMENT') THEN m.amount
               WHEN m.movement_type='EXPENSE' THEN -m.amount ELSE 0 END), 0)
             ELSE coalesce(s.expected_amount, s.counted_amount, s.opening_amount)
           END AS "expectedAmount",
           s.counted_amount AS "countedAmount", s.difference_amount AS "differenceAmount",
           coalesce(sum(CASE WHEN m.movement_type IN ('INCOME','REPLENISHMENT') THEN m.amount ELSE 0 END), 0) AS "totalIncome",
           coalesce(sum(CASE WHEN m.movement_type='EXPENSE' THEN m.amount ELSE 0 END), 0) AS "totalOutflow",
           s.status
    FROM cash_sessions s
    LEFT JOIN cash_movements m ON m.session_id=s.id
    WHERE s.agency_id=?
    GROUP BY s.id, s.opened_at, s.opening_amount, s.closed_at, s.expected_amount,
             s.counted_amount, s.difference_amount, s.status
    ORDER BY s.id DESC LIMIT 30
    """, u.agency.id);
 }

 @PostMapping("/open")
 @Transactional
 Map<String,Object> open(@RequestBody(required=false) OpenInput req, Authentication auth) {
  AppUser u = user(auth);
  lockAgency(u);
  if (!jdbc.queryForList(
    "SELECT id FROM cash_sessions WHERE agency_id=? AND status='OPEN'",
    Long.class, u.agency.id
  ).isEmpty()) {
   throw new IllegalArgumentException("Esta sucursal ya tiene una caja abierta.");
  }

  // Primera sesión: S/ 50,000. Sesiones posteriores: saldo del último cierre.
  // Si solo existen cierres antiguos en cero y no hay movimientos financieros,
  // se recupera el fondo inicial que nunca llegó a inicializarse.
  BigDecimal openingAmount = carriedBalance(u.agency.id).setScale(2);
  jdbc.update(
    "INSERT INTO cash_sessions(agency_id, opened_by_id, opened_at, opening_amount, status) VALUES (?,?,now(),?,'OPEN')",
    u.agency.id, u.id, openingAmount
  );
  return state(u.agency.id);
 }

 @PostMapping("/close")
 @Transactional
 Map<String,Object> close(Authentication auth) {
  AppUser u = user(auth);
  lockAgency(u);
  Long id = openSession(u.agency.id);

  // El sistema calcula el saldo final. No se solicita al asesor ingresar un monto.
  BigDecimal closingBalance = balance(id).setScale(2);

  // Se conserva counted_amount por compatibilidad con el esquema V6 y sesiones antiguas.
  // En el cierre automático ambos valores coinciden y la diferencia siempre es cero.
  jdbc.update("""
    UPDATE cash_sessions
    SET status='CLOSED', closed_by_id=?, closed_at=now(),
        expected_amount=?, counted_amount=?, difference_amount=0,
        closing_note='Cierre automático: saldo calculado por el sistema'
    WHERE id=? AND status='OPEN'
    """, u.id, closingBalance, closingBalance, id);

  return state(u.agency.id);
 }

 @ExceptionHandler(IllegalArgumentException.class)
 ResponseEntity<Map<String,String>> badInput(IllegalArgumentException ex) {
  return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
 }
}
