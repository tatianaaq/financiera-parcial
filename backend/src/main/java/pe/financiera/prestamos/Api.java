package pe.financiera.prestamos;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import java.math.*;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

record ClientInput(
 @NotBlank(message="Ingresa el DNI.") @Pattern(regexp="\\d{8}",message="El DNI debe contener exactamente 8 números, sin letras ni símbolos.") String dni,
 @NotBlank(message="Ingresa los nombres.") @Size(max=80,message="Los nombres no pueden superar 80 caracteres.") @Pattern(regexp="[\\p{L}]+(?:[ '\\-][\\p{L}]+)*",message="Usa letras, espacios, apóstrofes o guiones en los nombres.") String names,
 @NotBlank(message="Ingresa los apellidos.") @Size(max=80,message="Los apellidos no pueden superar 80 caracteres.") @Pattern(regexp="[\\p{L}]+(?:[ '\\-][\\p{L}]+)*",message="Usa letras, espacios, apóstrofes o guiones en los apellidos.") String surnames,
 @Pattern(regexp="9\\d{8}",message="El celular debe tener 9 dígitos y comenzar con 9.") String phone,
 @Size(max=200,message="La dirección no puede superar 200 caracteres.") String address,
 @Size(max=80) String department,
 @Size(max=80) String province,
 @Size(max=80) String district,
 @Pattern(regexp="[0-9]{6}",message="El UBIGEO debe contener seis dígitos.") String ubigeo,
 @Size(max=200) String addressReference,
 @NotBlank(message="Consulta el DNI antes de guardar.") String verificationId){}
record ClientAddressInput(
 @NotBlank(message="Selecciona un departamento.") @Size(max=80) String department,
 @NotBlank(message="Selecciona una provincia.") @Size(max=80) String province,
 @NotBlank(message="Selecciona un distrito.") @Size(max=80) String district,
 @NotBlank(message="Selecciona una ubicación del catálogo UBIGEO.") @Pattern(regexp="[0-9]{6}",message="El UBIGEO debe contener seis dígitos.") String ubigeo,
 @Size(max=200,message="La dirección no puede superar 200 caracteres.") String address,
 @Size(max=200) String addressReference) {}
record DniLookupInput(@NotBlank(message="Ingresa el DNI.") @Pattern(regexp="\\d{8}",message="El DNI debe contener exactamente 8 números.") String dni){}
record LoanInput(@NotNull Long clientId,
 @NotBlank(message="Ingresa un monto.") @Size(max=5,message="El monto no puede superar S/ 10,000.") @Pattern(regexp="[0-9]+",message="El monto debe contener únicamente dígitos enteros.") String amount,
 @NotBlank(message="Ingresa el número de cuotas.") @Size(max=2,message="El número de cuotas debe estar entre 1 y 36.") @Pattern(regexp="[0-9]+",message="El número de cuotas debe contener únicamente dígitos enteros.") String installments, String documentType, String documentNumber, Boolean customerAccepted, LocalDate loanDate, LocalDate quoteDate) {
 BigDecimal amountValue(){return new BigDecimal(amount);}
 int installmentsValue(){return Integer.parseInt(installments);}
}
record ClientView(Long id,String dni,String names,String surnames,String phone,String address,String department,String province,String district,String ubigeo,String addressReference,LocalDate registeredAt,boolean active,String agency,Long agencyId){}
record AgencyView(Long id,String name,boolean enabled){}

@RestController @RequestMapping("/api")
class Api {
 private static final BigDecimal ZERO=BigDecimal.ZERO, LIMIT=new BigDecimal("10000.00"), AGENCY_LIMIT=new BigDecimal("50000.00"), TEA=new BigDecimal("0.30");
 private final JdbcTemplate jdbc;private final DocumentLinkRepository documentLinks;private final ClientRepository clients;private final LoanRepository loans;private final InstallmentRepository installments;private final UserRepository users;private final AgencyRepository agencies;private final DniVerificationService dniVerification;private final UbigeoCatalog ubigeos;
 Api(JdbcTemplate jdbc,ClientRepository c,LoanRepository l,InstallmentRepository i,UserRepository u,AgencyRepository a,DniVerificationService dniVerification,UbigeoCatalog ubigeos,DocumentLinkRepository documentLinks){this.jdbc=jdbc;this.documentLinks=documentLinks;clients=c;loans=l;installments=i;users=u;agencies=a;this.dniVerification=dniVerification;this.ubigeos=ubigeos;}
 AppUser actor(Authentication auth){return users.findByUsername(auth.getName()).orElseThrow();}
 String normalizedRole(AppUser u){if(u==null||u.role==null)return "";String role=u.role.trim().toUpperCase(Locale.ROOT);return role.startsWith("ROLE_")?role.substring(5):role;}
 boolean admin(AppUser u){return "ADMIN".equals(normalizedRole(u));}
 boolean advisor(AppUser u){return "ADVISOR".equals(normalizedRole(u));}
 List<Loan> scopedLoans(AppUser u){return admin(u)?loans.findAllByOrderByIdDesc():loans.findByAgency_IdOrderByIdDesc(u.agency.id);}
 Map<String,Object> profile(AppUser u){boolean agencyEnabled=u.agency!=null&&u.agency.enabled;return Map.of("id",u.id,"username",u.username,"role",normalizedRole(u),"agency",u.agency==null?"Todas las sedes":u.agency.name,"agencyId",u.agency==null?0:u.agency.id,"enabled",u.enabled,"agencyEnabled",agencyEnabled,"canRegisterClients",u.enabled&&agencyEnabled&&advisor(u));}
 @GetMapping("/me") Map<String,Object> me(Authentication a){return profile(actor(a));}
 @PostMapping("/clients/dni-lookup") ResponseEntity<?> lookupDni(@Valid @RequestBody DniLookupInput request,Authentication auth){
  try{return ResponseEntity.ok(dniVerification.lookup(request.dni(),actor(auth)));}
  catch(DniLookupException e){return ResponseEntity.status(e.status).body(Map.of("error",e.getMessage()));}
 }
  @GetMapping("/dashboard")
  @Transactional(readOnly=true)
  Map<String,Object> dashboard(Authentication a) {
   AppUser u=actor(a);
   // El resumen usa TODA la cartera de la sede, no el filtro operativo
   // de /loans que oculta préstamos pagados/judiciales y préstamos sin
   // cuotas vencidas ni cuotas del mes actual.
   List<Loan> ls=scopedLoans(u);
   Set<Long> ids=ls.stream().map(x->x.id).collect(Collectors.toSet());
   List<Installment> all=ids.isEmpty()?List.of():installments.findByLoanIdInOrderByDueDate(ids);
   LocalDate today=LoanCalendar.todayInLima();
   List<Installment> late=all.stream()
           .filter(x->x.dueDate.isBefore(today)&&x.outstanding().signum()>0)
           .toList();
   BigDecimal recovered=all.stream()
           .map(x->x.principalPaid.add(x.interestPaid).add(x.insurancePaid))
           .reduce(ZERO,BigDecimal::add);
   BigDecimal overdueBalance=late.stream()
           .map(Installment::outstanding)
           .reduce(ZERO,BigDecimal::add);
   BigDecimal originalCapital=ls.stream()
           .map(x->x.principal==null?ZERO:x.principal)
           .reduce(ZERO,BigDecimal::add);
   List<Map<String,Object>> recentLoans=ls.stream()
           .limit(5)
           .map(this::loanView)
           .toList();

   Map<String,Object> result=new LinkedHashMap<>();
   result.put("clients",admin(u)?clients.count():clients.countByAgency_Id(u.agency.id));
   result.put("activeLoans",ls.stream().filter(x->"ACTIVO".equals(x.status)).count());
   result.put("totalLoans",ls.size());
   result.put("originalCapital",originalCapital);
   result.put("portfolio",ls.stream().filter(x->"ACTIVO".equals(x.status))
           .map(x->x.outstandingPrincipal).reduce(ZERO,BigDecimal::add));
   result.put("recovered",recovered);
   result.put("overdueBalance",overdueBalance);
   result.put("overdueInstallments",(long)late.size());
   result.put("agency",u.agency==null?"Todas las sedes":u.agency.name);
   result.put("recentLoans",recentLoans);
   return result;
  }
 @GetMapping("/dashboard/agencies") List<Map<String,Object>> agencyDashboard(Authentication a){AppUser user=actor(a);if(!admin(user))throw new org.springframework.security.access.AccessDeniedException("Solo el administrador puede consultar el consolidado de agencias.");return agencies.findAll().stream().map(agency->{List<Loan> ls=loans.findByAgency_IdOrderByIdDesc(agency.id);Set<Long> ids=ls.stream().map(l->l.id).collect(Collectors.toSet());List<Installment> rows=ids.isEmpty()?List.of():installments.findByLoanIdInOrderByDueDate(ids);List<Installment> late=rows.stream().filter(i->i.dueDate.isBefore(LoanCalendar.todayInLima())&&i.outstanding().signum()>0).toList();long overdue=late.size();BigDecimal recovered=rows.stream().map(i->i.principalPaid.add(i.interestPaid).add(i.insurancePaid)).reduce(ZERO,BigDecimal::add);BigDecimal overdueBalance=late.stream().map(Installment::outstanding).reduce(ZERO,BigDecimal::add);return Map.<String,Object>of("id",agency.id,"name",agency.name,"enabled",agency.enabled,"clients",clients.countByAgency_Id(agency.id),"activeLoans",ls.stream().filter(l->"ACTIVO".equals(l.status)).count(),"totalLoans",ls.size(),"portfolio",ls.stream().filter(l->"ACTIVO".equals(l.status)).map(l->l.outstandingPrincipal).reduce(ZERO,BigDecimal::add),"recovered",recovered,"overdueBalance",overdueBalance,"overdueInstallments",overdue);}).toList();}
  ClientView clientView(Client c){Agency agency=c.agency;return new ClientView(c.id,c.dni,c.names,c.surnames,c.phone,c.address,c.department,c.province,c.district,c.ubigeo,c.addressReference,c.registeredAt,c.active,agency==null?"":agency.getName(),agency==null?null:agency.getId());}
 @GetMapping("/locations/ubigeos") List<UbigeoEntry> ubigeoCatalog(Authentication auth){actor(auth);return ubigeos.entries();}
  Client visibleClient(Long id,AppUser user){if(admin(user))return clients.findById(id).orElseThrow(()->new IllegalArgumentException("Cliente no encontrado."));if(user.agency==null)throw new org.springframework.security.access.AccessDeniedException("La cuenta no tiene una sede asignada.");return clients.findByIdAndAgency_Id(id,user.agency.id).orElseThrow(()->new org.springframework.security.access.AccessDeniedException("Este cliente pertenece a otra sede o ya no está disponible en tu cartera."));}
  @GetMapping("/clients") @Transactional(readOnly=true) List<ClientView> searchClients(@RequestParam(defaultValue="") String q,@RequestParam(required=false) Long agencyId,Authentication auth){if(!q.isBlank()&&!q.matches("(?U)(?:[\\p{L}\\p{M} ]+|[0-9]+)"))throw new IllegalArgumentException("La búsqueda solo admite un nombre o un DNI.");AppUser user=actor(auth);if(!admin(user)&&agencyId!=null&&(user.agency==null||!agencyId.equals(user.agency.id)))throw new org.springframework.security.access.AccessDeniedException("No puedes consultar otra sede");List<Client> result;if(admin(user)){result=agencyId==null?clients.findAll():clients.findAllByAgency_IdOrderByIdDesc(agencyId);if(!q.isBlank()){String term=q.toLowerCase(Locale.ROOT);result=result.stream().filter(c->(c.dni+" "+c.names+" "+c.surnames).toLowerCase(Locale.ROOT).contains(term)).toList();}}else result=q.isBlank()?clients.findAllByAgency_IdOrderByIdDesc(user.agency.id):clients.searchForAgency(user.agency.id,q);return result.stream().map(this::clientView).toList();}
 /** Estado de registro: no genera un 404 esperado en la consola del navegador. */
 @GetMapping("/clients/registration-status") @Transactional(readOnly=true)
 Map<String,Object> registrationStatus(@RequestParam String dni,Authentication auth){
  actor(auth);
  if(dni==null||!dni.matches("\\d{8}"))throw new IllegalArgumentException("Ingresa un DNI de exactamente ocho dígitos.");
  return clients.findByDni(dni).<Map<String,Object>>map(c->{
   // Map.of() no admite valores null. Algunos registros antiguos pueden tener
   // nombres o apellidos incompletos; LinkedHashMap permite devolver esos campos.
   Map<String,Object> response=new LinkedHashMap<>();
   response.put("exists",true);
   response.put("id",c.id);
   response.put("dni",c.dni);
   response.put("names",c.names);
   response.put("surnames",c.surnames);
   response.put("agency",c.agency==null?"Sin agencia":c.agency.name);
   return response;
  }).orElseGet(()->Map.of("exists",false));
 }
 @GetMapping("/clients/without-active-loans") @Transactional(readOnly=true) List<ClientView> clientsWithoutActiveLoans(@RequestParam(required=false) Long agencyId,Authentication auth){AppUser user=actor(auth);List<Client> result;if(admin(user)){result=agencyId==null?clients.findClientsWithoutActiveLoans():clients.findClientsWithoutActiveLoansByAgency(agencyId);}else{if(user.agency==null)throw new org.springframework.security.access.AccessDeniedException("La cuenta no tiene una sede asignada.");if(agencyId!=null&&!agencyId.equals(user.agency.id))throw new org.springframework.security.access.AccessDeniedException("No puedes consultar otra sede");result=clients.findClientsWithoutActiveLoansByAgency(user.agency.id);}return result.stream().map(this::clientView).toList();}
 @GetMapping("/clients/credit-summary") @Transactional(readOnly=true) List<Map<String,Object>> clientCreditSummary(Authentication auth){AppUser user=actor(auth);List<Client> visible=admin(user)?clients.findAll():clients.findAllByAgency_IdOrderByIdDesc(user.agency.id);LocalDate today=LoanCalendar.todayInLima();return visible.stream().map(c->{List<Loan> records=admin(user)?loans.findByClientIdOrderByIdDesc(c.id):loans.findByClientAndAgency(c.id,user.agency.id);List<Loan> active=records.stream().filter(l->"ACTIVO".equals(l.status)).toList();Set<Long> ids=active.stream().map(l->l.id).collect(Collectors.toSet());List<Installment> due=ids.isEmpty()?List.of():installments.findByLoanIdInOrderByDueDate(ids);long overdue=due.stream().filter(i->i.dueDate.isBefore(today)&&i.outstanding().signum()>0).count();BigDecimal balance=active.stream().map(l->l.outstandingPrincipal).reduce(ZERO,BigDecimal::add);String status=overdue>0?"MOROSO":active.isEmpty()?"SIN_CREDITOS":"AL_DIA";return Map.<String,Object>of("clientId",c.id,"dni",c.dni,"loans",records.size(),"activeLoans",active.size(),"outstandingPrincipal",balance,"overdueInstallments",overdue,"creditStatus",status);}).toList();}
 @GetMapping("/clients/by-dni") @Transactional(readOnly=true) ResponseEntity<?> lookupClientByDni(@RequestParam String dni,Authentication auth){if(!dni.matches("\\d{8}"))throw new IllegalArgumentException("Escribe un DNI de 8 números para buscar.");AppUser user=actor(auth);Optional<Client> found=admin(user)?clients.findAll().stream().filter(c->c.dni.equals(dni)).findFirst():clients.findForAgency(user.agency.id,dni);return found.<ResponseEntity<?>>map(c->ResponseEntity.ok(clientView(c))).orElseGet(()->ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error","No hay un cliente con ese DNI en tu sede. Puedes registrarlo aquí si pertenece a esta cartera.")));}
 @PostMapping("/clients") @Transactional ClientView createClient(@Valid @RequestBody ClientInput x,Authentication auth){
  AppUser user=actor(auth);
  if(user.agency==null||!advisor(user))throw new IllegalArgumentException("Registra cada cliente desde la cuenta de asesor de su sede.");
  if(clients.existsByDni(x.dni()))throw new DniLookupException(409,"Este DNI ya se encuentra registrado en el sistema.");
  // La consulta al proveedor y su ticket siguen siendo obligatorios; la identidad no se confía al navegador.
  VerifiedIdentity identity=dniVerification.consume(x.verificationId(),x.dni(),user);
  if(!identity.names().equals(x.names().trim())||!identity.surnames().equals(x.surnames().trim()))throw new DniLookupException(400,"Los nombres deben coincidir con la consulta validada. Vuelve a consultar el DNI.");
  // Los datos de contacto son opcionales en el alta, pero si se proporcionan una ubicación debe ser consistente.
  boolean locationPresent=java.util.stream.Stream.of(x.department(),x.province(),x.district(),x.ubigeo()).anyMatch(v->v!=null&&!v.isBlank());
  UbigeoEntry official=null;
  if(locationPresent){
   if(java.util.stream.Stream.of(x.department(),x.province(),x.district(),x.ubigeo()).anyMatch(v->v==null||v.isBlank()))throw new IllegalArgumentException("Completa departamento, provincia, distrito y UBIGEO juntos.");
   official=validateLocation(x.department(),x.province(),x.district(),x.ubigeo());
  }
  if(x.address()!=null&&!x.address().isBlank()&&official==null)throw new IllegalArgumentException("Para guardar una dirección selecciona primero su UBIGEO.");
  Client c=new Client();c.agency=user.agency;c.dni=identity.dni();c.names=identity.names();c.surnames=identity.surnames();
  c.phone=blankToNull(x.phone());c.address=blankToNull(x.address());
  if(official!=null){c.department=official.department();c.province=official.province();c.district=official.district();c.ubigeo=official.ubigeo();}
  c.addressReference=blankToNull(x.addressReference());
  return clientView(clients.saveAndFlush(c));
 }
 @PutMapping("/clients/{id}/address") @Transactional ClientView updateClientAddress(@PathVariable Long id,@Valid @RequestBody ClientAddressInput input,Authentication auth){AppUser user=actor(auth);if(!advisor(user))throw new org.springframework.security.access.AccessDeniedException("Solo el asesor asignado puede actualizar el domicilio del cliente.");Client client=visibleClient(id,user);UbigeoEntry official=validateLocation(input.department(),input.province(),input.district(),input.ubigeo());client.department=official.department();client.province=official.province();client.district=official.district();client.ubigeo=official.ubigeo();client.address=input.address().trim();client.addressReference=blankToNull(input.addressReference());return clientView(clients.saveAndFlush(client));}
 UbigeoEntry validateLocation(String department,String province,String district,String code){UbigeoEntry official=ubigeos.find(code).orElseThrow(()->new IllegalArgumentException("El UBIGEO no existe en el catálogo del INEI."));if(!ubigeos.same(official.department(),department)||!ubigeos.same(official.province(),province)||!ubigeos.same(official.district(),district))throw new IllegalArgumentException("Departamento, provincia, distrito y UBIGEO deben coincidir con el catálogo oficial.");return official;}
 String blankToNull(String value){return value==null||value.isBlank()?null:value.trim();}
 String normalizePhone(String value){if(value==null||value.isBlank())return null;String digits=value.replaceAll("\\D","");return digits.length()==11&&digits.startsWith("51")?digits.substring(2):digits;}
  @GetMapping("/clients/{id}") @Transactional(readOnly=true) ClientView clientDetail(@PathVariable Long id,Authentication auth){return clientView(visibleClient(id,actor(auth)));}
  @GetMapping("/clients/{id}/loans") @Transactional(readOnly=true) List<Map<String,Object>> clientLoans(@PathVariable Long id,Authentication auth){AppUser user=actor(auth);Client c=visibleClient(id,user);List<Loan> result=admin(user)?loans.findByClientIdOrderByIdDesc(id):loans.findByClientAndAgency(id,user.agency.id);return result.stream().map(this::loanView).toList();}
 @GetMapping("/loans") @Transactional(readOnly=true)
 List<Map<String,Object>> listLoans(
         @RequestParam(required=false) Long agencyId,
         @RequestParam(defaultValue="") String name,
         @RequestParam(defaultValue="") String document,
         @RequestParam(defaultValue="DEFAULT") String portfolioFilter,
         Authentication a) {
  AppUser user=actor(a);
  boolean searching=!name.isBlank()||!document.isBlank();
  if(!admin(user) && agencyId!=null && !(advisor(user) && user.enabled && user.agency!=null && user.agency.enabled))
   throw new org.springframework.security.access.AccessDeniedException("Se requiere un asesor habilitado para consultar sedes.");
  if(!admin(user)&&user.agency==null)
   throw new org.springframework.security.access.AccessDeniedException("La cuenta no tiene una sede asignada.");

  List<Loan> result;
  if(searching){
   // La búsqueda explícita puede localizar préstamos de otras sedes; sin búsqueda,
   // el asesor recibe exclusivamente la cartera visible de su propia sucursal.
   result=loans.searchAcrossAgencies(name.trim(),document.trim());
   if(agencyId!=null) result=result.stream()
           .filter(l->l.agency!=null&&agencyId.equals(l.agency.id)).toList();
  } else if(admin(user)) {
   result=agencyId==null?loans.findAllByOrderByIdDesc():loans.findByAgency_IdOrderByIdDesc(agencyId);
  } else {
   result=loans.findByAgency_IdOrderByIdDesc(agencyId != null ? agencyId : user.agency.id);
  }

  List<Map<String,Object>> views=result.stream().map(this::loanView).toList();
  String normalizedPortfolioFilter=portfolioFilter==null?"DEFAULT":portfolioFilter.trim().toUpperCase(Locale.ROOT);
  if(!searching&&!admin(user)&&"DEFAULT".equals(normalizedPortfolioFilter)) return views.stream().filter(this::isVisibleInDefaultPortfolio).toList();
  if(!"DEFAULT".equals(normalizedPortfolioFilter)) return views.stream().filter(loan->matchesPortfolioFilter(loan,normalizedPortfolioFilter)).toList();
  return views;
 }

 private boolean isVisibleInDefaultPortfolio(Map<String,Object> loan){
   String status=String.valueOf(loan.getOrDefault("status","")).trim().toUpperCase(Locale.ROOT);
   // Los préstamos pagados o derivados a cobranza judicial solo se consultan
   // mediante una búsqueda explícita, incluso si conservan cuotas históricas.
   if(Set.of("JUDICIAL","FINALIZADO","PAGADO","PAGADA","CANCELADO","CERRADO").contains(status)) return false;

   int pendingCount=((Number)loan.getOrDefault("pendingInstallmentCount",0)).intValue();
   if(pendingCount<=0 || "PAGADA".equalsIgnoreCase(String.valueOf(loan.get("installmentAlert")))) return false;

   // Cartera inicial: únicamente préstamos de esta sede con cuotas morosas
   // o cuotas pendientes cuyo vencimiento pertenece al mes calendario actual.
   // Un préstamo cuya próxima cuota vence el mes siguiente no entra todavía.
   return Boolean.TRUE.equals(loan.get("hasOverdueInstallments"))
           || Boolean.TRUE.equals(loan.get("hasCurrentMonthInstallments"));
  }



 private boolean matchesPortfolioFilter(Map<String,Object> loan,String filter){
   String normalizedStatus=String.valueOf(loan.getOrDefault("status","")).trim().toUpperCase(Locale.ROOT);
   String alert=String.valueOf(loan.getOrDefault("installmentAlert","")).trim().toUpperCase(Locale.ROOT);
   return switch(filter){
    case "MOROSO" -> !"JUDICIAL".equals(normalizedStatus)
            && !Set.of("FINALIZADO","PAGADO","PAGADA","CANCELADO","CERRADO").contains(normalizedStatus)
            && (Boolean.TRUE.equals(loan.get("hasOverdueInstallments")) || "MOROSO".equals(alert));
    case "VENCE_HOY" -> Boolean.TRUE.equals(loan.get("hasDueToday")) || "VENCE_HOY".equals(alert);
    case "VENCE_SEMANA" -> Boolean.TRUE.equals(loan.get("hasDueThisWeek")) || "VENCE_SEMANA".equals(alert);
    case "VIGENTE_MES" -> Boolean.TRUE.equals(loan.get("hasCurrentMonthInstallments"))
            && !Boolean.TRUE.equals(loan.get("hasOverdueInstallments"))
            && !Set.of("JUDICIAL","FINALIZADO","PAGADO","PAGADA","CANCELADO","CERRADO").contains(normalizedStatus);
    case "PAGADO" -> !"JUDICIAL".equals(normalizedStatus)
            && (Set.of("PAGADO","PAGADA","FINALIZADO","CANCELADO","CERRADO").contains(normalizedStatus)
                || "PAGADA".equals(alert)
                || ((Number)loan.getOrDefault("pendingInstallmentCount",0)).intValue() <= 0);
    case "JUDICIAL" -> "JUDICIAL".equals(normalizedStatus);
    default -> true;
   };
 }
 Map<String,Object> loanView(Loan l){
  List<Installment> loanInstallments=installments.findByLoanIdOrderByNumber(l.id);
  BigDecimal totalOutstanding=loanInstallments.stream().map(Installment::outstanding).reduce(ZERO,BigDecimal::add);
  LocalDate today=LoanCalendar.todayInLima();
  LocalDate weekEnd=today.plusDays(7L-today.getDayOfWeek().getValue());
  List<Installment> pendingInstallments=loanInstallments.stream().filter(i->i.outstanding().signum()>0).toList();
  long overdueInstallmentCount=pendingInstallments.stream().filter(i->i.dueDate.isBefore(today)).count();
  long maxOverdueDays=pendingInstallments.stream().filter(i->i.dueDate.isBefore(today))
          .mapToLong(i->java.time.temporal.ChronoUnit.DAYS.between(i.dueDate,today)).max().orElse(0L);
  boolean hasOverdueInstallments=overdueInstallmentCount>0;
  boolean hasDueToday=pendingInstallments.stream().anyMatch(i->i.dueDate.equals(today));
  boolean hasDueThisWeek=pendingInstallments.stream().anyMatch(i->i.dueDate.isAfter(today)&&!i.dueDate.isAfter(weekEnd));
  boolean hasCurrentMonthInstallments=pendingInstallments.stream().anyMatch(i->i.dueDate.getYear()==today.getYear()&&i.dueDate.getMonthValue()==today.getMonthValue());
  LocalDate nextPendingDueDate=pendingInstallments.stream().map(i->i.dueDate).min(LocalDate::compareTo).orElse(null);
  String installmentAlert=pendingInstallments.isEmpty()?"PAGADA":hasOverdueInstallments?"MOROSO":hasDueToday?"VENCE_HOY":hasDueThisWeek?"VENCE_SEMANA":"AL_DIA";
  Map<String,Object> view=new LinkedHashMap<>();
  view.put("hasOverdueInstallments",hasOverdueInstallments);
  view.put("hasDueToday",hasDueToday);
  view.put("hasDueThisWeek",hasDueThisWeek);
  view.put("overdueInstallmentCount",overdueInstallmentCount);
  view.put("maxOverdueDays",maxOverdueDays);
  view.put("pendingInstallmentCount",pendingInstallments.size());
  view.put("nextPendingDueDate",nextPendingDueDate);
  view.put("installmentAlert",installmentAlert);
  view.put("hasCurrentMonthInstallments",hasCurrentMonthInstallments);view.put("id",l.id);view.put("clientId",l.client.id);view.put("client",l.borrowerName!=null?l.borrowerName:l.company==null?l.client.names+" "+l.client.surnames:l.company.legalName);
 view.put("dni",l.client.dni);
 view.put("documentType",l.documentType);
 view.put("borrowerDocument",l.borrowerDocument==null?l.client.dni:l.borrowerDocument);
 view.put("responsibleDni",l.responsibleDni==null?l.client.dni:l.responsibleDni);
 if(l.company!=null){view.put("companyRuc",l.company.ruc);view.put("companyName",l.borrowerName!=null?l.borrowerName:l.company.legalName);}
 if(l.representativeName!=null)view.put("representativeName",l.representativeName);view.put("agency",l.agency.getName());view.put("agencyId",l.agency.getId());view.put("principal",l.principal);view.put("outstandingPrincipal",l.outstandingPrincipal);view.put("totalOutstanding",totalOutstanding);if(l.annualRate!=null)view.put("annualRate",l.annualRate);view.put("installments",l.installments);view.put("disbursedAt",l.disbursedAt);view.put("status",LoanCollectionStatus.forLoan(l,loanInstallments,today));if(l.acceptanceRecordedAt!=null)view.put("acceptanceRecordedAt",l.acceptanceRecordedAt);return view;}
  void validateLoanInput(LoanInput input){BigDecimal amount=input.amountValue();int count=input.installmentsValue();if(amount.signum()<=0||amount.compareTo(LIMIT)>0)throw new IllegalArgumentException("El monto debe ser un entero entre S/ 1 y S/ 10,000.");if(count<1||count>36)throw new IllegalArgumentException("El número de cuotas debe ser un entero entre 1 y 36.");}
  LocalDate resolveLoanDate(LoanInput input){
   LocalDate today=LoanCalendar.todayInLima();
   LocalDate selected=input.loanDate()==null?today:input.loanDate();
   if(selected.isAfter(today)) throw new IllegalArgumentException("La fecha del préstamo no puede ser futura.");
   return selected;
  }
  record BorrowerSelection(String type,String document,DocumentLink link) {}
  BorrowerSelection borrower(LoanInput input,Client client){
   String type=input.documentType()==null||input.documentType().isBlank()?"DNI":input.documentType();
   if("DNI".equals(type)){
    if(input.documentNumber()!=null&&!input.documentNumber().isBlank()&&!client.dni.equals(input.documentNumber()))throw new IllegalArgumentException("El DNI del préstamo no corresponde al responsable.");
    return new BorrowerSelection("DNI",client.dni,null);
   }
   if(!type.equals("RUC10")&&!type.equals("RUC20"))throw new IllegalArgumentException("Tipo de documento no admitido.");
   String number=input.documentNumber();
   if(!RucLookupController.isValidRuc(number)||!number.startsWith(type.equals("RUC10")?"10":"20"))throw new IllegalArgumentException("El RUC es inválido.");
   DocumentLink link=documentLinks.findByDocumentNumber(number).orElseThrow(()->new IllegalArgumentException("Primero vincula y verifica el documento en Clientes."));
   if(!link.documentType.equals(type)||!link.client.id.equals(client.id)||!link.documentsReviewed)throw new IllegalArgumentException("El RUC no corresponde al DNI responsable verificado.");
   if(link.checkedAt.isBefore(java.time.Instant.now().minus(java.time.Duration.ofDays(30))))throw new IllegalArgumentException("La verificación documental ha vencido; vuelve a vincular el RUC.");
   if(type.equals("RUC20")&&link.company==null)throw new IllegalArgumentException("Falta registrar la empresa prestataria.");
   return new BorrowerSelection(type,number,link);
  }
  /** Consulta informativa del cupo para el asesor autenticado. No reemplaza la validación transaccional. */
  @GetMapping("/loans/agency-limit") @Transactional(readOnly=true)
  Map<String,Object> agencyLimit(Authentication auth){
   AppUser user=actor(auth);
   if(user.agency==null||!user.agency.enabled)throw new IllegalArgumentException("La cuenta no tiene una sucursal habilitada.");
   BigDecimal committed=loans.activeOriginalCapitalByAgency(user.agency.id);
   return Map.of("agencyId",user.agency.id,"agency",user.agency.name,"limit",AGENCY_LIMIT,
     "used",committed,"available",AGENCY_LIMIT.subtract(committed).max(ZERO));
  }
  @PostMapping("/loans/evaluation") @Transactional(readOnly=true) Map<String,Object> evaluateLoan(@Valid @RequestBody LoanInput x,Authentication auth){validateLoanInput(x);BigDecimal amount=x.amountValue();int count=x.installmentsValue();AppUser user=actor(auth);if(user.agency==null||!user.agency.enabled)throw new IllegalArgumentException("La cuenta no tiene una sede habilitada");Client c=clients.findById(x.clientId()).orElseThrow(()->new IllegalArgumentException("Cliente no encontrado"));BorrowerSelection borrower=borrower(x,c);
  // Se reutiliza el cliente nacional y la sede del asesor autenticado.
  if(!c.active)throw new IllegalArgumentException("El cliente está inactivo");BigDecimal original=loans.pendingOriginalCapitalByDni(c.dni),available=LIMIT.subtract(original).max(ZERO);if(overdue(c.dni))throw new IllegalArgumentException("Cliente con cuotas vencidas: debe regularizar su situación");if(original.add(amount).compareTo(LIMIT)>0)throw new IllegalArgumentException("El capital original activo global excedería S/ 10,000. Disponible: S/ "+available);
  BigDecimal agencyUsed=loans.activeOriginalCapitalByAgency(user.agency.id);
  BigDecimal agencyAvailable=AGENCY_LIMIT.subtract(agencyUsed).max(ZERO);
  if(agencyUsed.add(amount).compareTo(AGENCY_LIMIT)>0)throw new IllegalArgumentException("La sucursal excedería su cupo de S/ 50,000. Disponible: S/ "+agencyAvailable);
  LocalDate selectedLoanDate=resolveLoanDate(x);
  Loan proposal=new Loan();proposal.principal=amount.setScale(2,RoundingMode.HALF_UP);proposal.installments=count;proposal.insurance=false;proposal.disbursedAt=selectedLoanDate;List<Installment> planned=calculateSchedule(proposal);BigDecimal total=planned.stream().map(Installment::outstanding).reduce(ZERO,BigDecimal::add).setScale(2,RoundingMode.HALF_UP);Map<String,Object> result=new LinkedHashMap<>();result.put("client",c.names+" "+c.surnames);result.put("dni",c.dni);result.put("agency",user.agency.name);result.put("principal",amount.setScale(2,RoundingMode.HALF_UP));result.put("installments",count);result.put("monthlyPaymentEstimate",planned.get(0).outstanding());result.put("totalPaymentEstimate",total);result.put("loanDate",selectedLoanDate);result.put("quoteDate",LoanCalendar.todayInLima());result.put("schedulePreview",planned.stream().map(i->Map.<String,Object>of("number",i.number,"dueDate",i.dueDate,"principal",i.principalDue,"interest",i.interestDue,"total",i.outstanding())).toList());result.put("availableOriginalCapital",available);result.put("agencyLimit",AGENCY_LIMIT);result.put("agencyUsed",agencyUsed);result.put("agencyAvailable",agencyAvailable);result.put("annualRate",TEA);result.put("documentType",borrower.type());result.put("borrowerDocument",borrower.document());result.put("responsibleDni",c.dni);result.put("borrowerName",borrower.link()!=null&&borrower.link().company!=null?borrower.link().company.legalName:c.names+" "+c.surnames);return result;}
  /** Bloquea la sesión activa y verifica el efectivo antes de crear el préstamo. */
  Long lockCashSessionForDisbursement(Long agencyId, BigDecimal amount){
   List<Long> sessions=jdbc.queryForList(
     "SELECT id FROM cash_sessions WHERE agency_id=? AND status='OPEN' FOR UPDATE",
     Long.class,agencyId);
   if(sessions.isEmpty())throw new IllegalArgumentException("No puedes desembolsar el préstamo: primero debes abrir la caja de la sucursal.");
   Long sessionId=sessions.get(0);
   BigDecimal balance=jdbc.queryForObject("""
     SELECT opening_amount + coalesce((
       SELECT sum(CASE
         WHEN movement_type IN ('INCOME','REPLENISHMENT') THEN amount
         WHEN movement_type='EXPENSE' THEN -amount
         ELSE 0 END)
       FROM cash_movements WHERE session_id=s.id
     ),0)
     FROM cash_sessions s WHERE s.id=?
     """,BigDecimal.class,sessionId);
   if(balance==null||balance.compareTo(amount)<0)
    throw new IllegalArgumentException("No hay efectivo suficiente en caja para desembolsar este préstamo. Saldo disponible: S/ "+(balance==null?BigDecimal.ZERO:balance));
   return sessionId;
  }

  void registerLoanDisbursement(Long sessionId, AppUser user, Loan loan){
   String description="Desembolso de préstamo #"+loan.id+" - "+loan.borrowerName;
   jdbc.update("""
     INSERT INTO cash_movements(session_id,recorded_by_id,created_at,movement_type,amount,description,request_key)
     VALUES (?,?,now(), 'EXPENSE', ?, ?, ?)
     """,sessionId,user.id,loan.principal,description,"loan-disbursement-"+loan.id);
  }

  @PostMapping("/loans") @Transactional Map<String,Object> createLoan(@Valid @RequestBody LoanInput x,Authentication auth){validateLoanInput(x);if(!Boolean.TRUE.equals(x.customerAccepted()))throw new IllegalArgumentException("No se registró el préstamo: se requiere la aceptación expresa del cliente informada por el asesor.");if(!LoanCalendar.todayInLima().equals(x.quoteDate()))throw new IllegalArgumentException("La fecha de la propuesta cambió. Vuelve a evaluar y muestra el cronograma actualizado al cliente.");LocalDate selectedLoanDate=resolveLoanDate(x);BigDecimal amount=x.amountValue();int count=x.installmentsValue();AppUser user=actor(auth);if(user.agency==null||!user.agency.enabled)throw new IllegalArgumentException("La cuenta no tiene una sede habilitada");Client c=clients.findByIdForUpdate(x.clientId()).orElseThrow(()->new IllegalArgumentException("Cliente no encontrado"));BorrowerSelection borrower=borrower(x,c);
  // Se reutiliza el cliente nacional y la sede del asesor autenticado.
  if(!c.active)throw new IllegalArgumentException("El cliente está inactivo");BigDecimal outstanding=loans.pendingOriginalCapitalByDni(c.dni);if(overdue(c.dni))throw new IllegalArgumentException("Cliente con cuotas vencidas: debe regularizar su situación");if(outstanding.add(amount).compareTo(LIMIT)>0)throw new IllegalArgumentException("El capital original activo global excedería S/ 10,000. Disponible: S/ "+LIMIT.subtract(outstanding));
  // Bloqueo transaccional por agencia: dos asesores simultáneos no pueden pasar el tope.
  agencies.findByIdForUpdate(user.agency.id).orElseThrow(()->new IllegalArgumentException("Sucursal no encontrada."));
  Long cashSessionId=lockCashSessionForDisbursement(user.agency.id,amount);
  BigDecimal agencyUsed=loans.activeOriginalCapitalByAgency(user.agency.id);
  if(agencyUsed.add(amount).compareTo(AGENCY_LIMIT)>0)throw new IllegalArgumentException("La sucursal excedería S/ 50,000 de capital original activo. Disponible: S/ "+AGENCY_LIMIT.subtract(agencyUsed).max(ZERO));
  Loan l=new Loan();l.client=c;l.documentType=borrower.type();l.borrowerDocument=borrower.document();l.responsibleDni=c.dni;l.documentLink=borrower.link();l.company=borrower.link()==null?null:borrower.link().company;l.borrowerName=l.company!=null?l.company.legalName:c.names+" "+c.surnames;l.representativeName=borrower.link()==null?null:borrower.link().representativeName;l.representativeRole=borrower.link()==null?null:borrower.link().representativeRole;l.agency=user.agency;l.createdBy=user;l.principal=amount.setScale(2,RoundingMode.HALF_UP);l.outstandingPrincipal=l.principal;l.installments=count;l.insurance=false;l.disbursedAt=selectedLoanDate;l.acceptanceRecordedAt=java.time.Instant.now();loans.saveAndFlush(l);generateSchedule(l);registerLoanDisbursement(cashSessionId,user,l);return loanView(l);}
 void generateSchedule(Loan loan) {
  for (Installment row : calculateSchedule(loan)) {
   // La mora del 1% diario es una regla del sistema para todas las sucursales.
   row.lateFeeEnabled = true;
   installments.save(row);
  }
 }
 List<Installment> calculateSchedule(Loan l){List<Installment> planned=new ArrayList<>();BigDecimal monthly=BigDecimal.valueOf(Math.pow(1.30,30.0/360.0)-1).setScale(12,RoundingMode.HALF_UP);MathContext mc=new MathContext(18,RoundingMode.HALF_UP);BigDecimal factor=BigDecimal.ONE.add(monthly).pow(l.installments,mc);BigDecimal annuityDenominator=BigDecimal.ONE.subtract(BigDecimal.ONE.divide(factor,mc));BigDecimal pay=l.principal.multiply(monthly).divide(annuityDenominator,2,RoundingMode.HALF_UP);BigDecimal balance=l.principal;for(int n=1;n<=l.installments;n++){BigDecimal interest=balance.multiply(monthly).setScale(2,RoundingMode.HALF_UP);BigDecimal principal=n==l.installments?balance:pay.subtract(interest).max(ZERO).min(balance);BigDecimal insurance=l.insurance?balance.multiply(new BigDecimal("0.0005")).setScale(2,RoundingMode.HALF_UP):ZERO;Installment i=new Installment();i.loan=l;i.number=n;i.dueDate=LoanCalendar.dueDate(l.disbursedAt,n);i.principalDue=principal;i.interestDue=interest;i.insuranceDue=insurance;planned.add(i);balance=balance.subtract(principal);}return planned;}
 boolean overdue(String dni){return loans.findByClientDniAndStatus(dni,"ACTIVO").stream().flatMap(l->installments.findByLoanIdOrderByNumber(l.id).stream()).anyMatch(i->i.dueDate.isBefore(LoanCalendar.todayInLima())&&i.outstanding().signum()>0);}
 @GetMapping("/loans/{id}/schedule")
 List<Map<String,Object>> schedule(@PathVariable Long id, Authentication auth) {
  Loan loan = visibleLoan(id, actor(auth));
  LocalDate today = LoanCalendar.todayInLima();
  return installments.findByLoanIdOrderByNumber(loan.id).stream()
      .map(row -> Map.<String,Object>of(
          "id", row.id, "number", row.number, "dueDate", row.dueDate,
          "principal", row.principalDue, "interest", row.interestDue,
          "paid", row.principalPaid.add(row.interestPaid).add(row.insurancePaid).add(row.lateFeePaid),
          "outstanding", row.outstandingOn(today), "status", row.status,
          "lateFeeOutstanding", InstallmentLateFee.pending(row, today),
          "cashPayoff", CashPaymentRounding.downToTenCents(row.outstandingOn(today).max(ZERO))))
      .toList();
 }
 Loan visibleLoan(Long id,AppUser user){Loan l=loans.findById(id).orElseThrow(()->new IllegalArgumentException("Préstamo no encontrado"));if(!admin(user) && !(advisor(user) && user.enabled && user.agency!=null && user.agency.enabled))throw new org.springframework.security.access.AccessDeniedException("Se requiere un asesor habilitado.");return l;}
 @GetMapping("/agencies") List<AgencyView> collectionAgencies(Authentication auth){AppUser user=actor(auth);if(!admin(user) && !(advisor(user) && user.enabled && user.agency!=null && user.agency.enabled))throw new org.springframework.security.access.AccessDeniedException("Se requiere un asesor habilitado.");return agencies.findAll().stream().filter(a->a.enabled).map(a->new AgencyView(a.id,a.name,a.enabled)).toList();}
 @GetMapping("/admin/agencies") List<AgencyView> agencies(){return agencies.findAll().stream().map(a->new AgencyView(a.id,a.name,a.enabled)).toList();}
 @GetMapping("/admin/users") List<Map<String,Object>> userList(){return users.findAll().stream().map(this::profile).toList();}
 @PostMapping("/admin/users") ResponseEntity<Map<String,String>> createUserDisabled(){throw new org.springframework.security.access.AccessDeniedException("La creación de cuentas está deshabilitada; se conservan las cuentas asignadas al proyecto.");}
 @ExceptionHandler({IllegalArgumentException.class,org.springframework.security.access.AccessDeniedException.class,DniLookupException.class}) ResponseEntity<Map<String,String>> businessError(RuntimeException e){HttpStatus status=e instanceof DniLookupException d?HttpStatus.valueOf(d.status):e instanceof org.springframework.security.access.AccessDeniedException?HttpStatus.FORBIDDEN:HttpStatus.BAD_REQUEST;return ResponseEntity.status(status).body(Map.of("error",e.getMessage()));}
 @ExceptionHandler(MethodArgumentNotValidException.class) ResponseEntity<Map<String,Object>> invalidFields(MethodArgumentNotValidException e){Map<String,String> fields=new LinkedHashMap<>();for(FieldError error:e.getBindingResult().getFieldErrors())fields.putIfAbsent(error.getField(),error.getDefaultMessage());return ResponseEntity.badRequest().body(Map.of("error","Revisa los campos marcados antes de guardar.","fieldErrors",fields));}
 @ExceptionHandler(HttpMessageNotReadableException.class) ResponseEntity<Map<String,String>> unreadableRequest(){return ResponseEntity.badRequest().body(Map.of("error","No se pudieron leer los datos enviados. Revisa el formato de cada campo e inténtalo de nuevo."));}
 @ExceptionHandler(DataIntegrityViolationException.class) ResponseEntity<Map<String,String>> duplicateData(){return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error","No se guardó: el DNI o documento está duplicado o existe un conflicto de integridad."));}
}
