package pe.financiera.prestamos;

import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import java.util.*;

interface AgencyRepository extends JpaRepository<Agency,Long>{
 Optional<Agency> findByName(String name);
 /** Serializa la creación de préstamos dentro de la misma sucursal. */
 @Lock(LockModeType.PESSIMISTIC_WRITE)
 @Query("select a from Agency a where a.id=:id")
 Optional<Agency> findByIdForUpdate(@Param("id") Long id);
}
interface UserRepository extends JpaRepository<AppUser,Long>{ Optional<AppUser> findByUsername(String username); List<AppUser> findAllByRole(String role); boolean existsByAgency_IdAndRole(Long agencyId,String role); }
interface ClientRepository extends JpaRepository<Client,Long>{
 Optional<Client> findByIdAndAgency_Id(Long id,Long agencyId);
 boolean existsByDni(String dni);
 @EntityGraph(attributePaths="agency") Optional<Client> findByDni(String dni);
 @Query("select c from Client c where c.agency.id=:agencyId and c.dni=:dni") Optional<Client> findForAgency(@Param("agencyId") Long agencyId,@Param("dni") String dni);
 @Query("select c from Client c where c.agency.id=:agencyId and (lower(c.dni) like lower(concat('%',:q,'%')) or lower(c.names) like lower(concat('%',:q,'%')) or lower(c.surnames) like lower(concat('%',:q,'%'))) order by c.id desc") List<Client> searchForAgency(@Param("agencyId") Long agencyId,@Param("q") String q);
 List<Client> findAllByAgency_IdOrderByIdDesc(Long agencyId);
 @Query("select c from Client c where not exists (select l.id from Loan l where l.client.id=c.id and l.status='ACTIVO') order by c.id desc")
 List<Client> findClientsWithoutActiveLoans();
 @Query("select c from Client c where c.agency.id=:agencyId and not exists (select l.id from Loan l where l.client.id=c.id and l.status='ACTIVO') order by c.id desc")
 List<Client> findClientsWithoutActiveLoansByAgency(@Param("agencyId") Long agencyId);
 long countByAgency_Id(Long agencyId);
 @Query("select count(c)>0 from Client c where c.id=:clientId and c.agency.id=:agencyId") boolean belongsToAgency(@Param("clientId") Long clientId,@Param("agencyId") Long agencyId);
 @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select c from Client c where c.id=:id") Optional<Client> findByIdForUpdate(@Param("id") Long id);
}
interface LoanRepository extends JpaRepository<Loan,Long>{
 @EntityGraph(attributePaths={"client","agency","createdBy","company"}) List<Loan> findAllByOrderByIdDesc();
 @EntityGraph(attributePaths={"client","agency","createdBy","company"}) List<Loan> findByAgency_IdOrderByIdDesc(Long agencyId);
 @EntityGraph(attributePaths={"client","agency","createdBy","company"})
 @Query("""
   select l from Loan l
   left join l.company c
   where (:name = '' or
          lower(coalesce(l.borrowerName,'')) like lower(concat('%',:name,'%')) or
          lower(concat(concat(l.client.names,' '),l.client.surnames)) like lower(concat('%',:name,'%')) or
          lower(coalesce(c.legalName,'')) like lower(concat('%',:name,'%')))
     and (:document = '' or
          lower(coalesce(l.borrowerDocument,'')) like lower(concat('%',:document,'%')) or
          lower(l.client.dni) like lower(concat('%',:document,'%')) or
          lower(coalesce(l.responsibleDni,'')) like lower(concat('%',:document,'%')))
   order by l.id desc
   """)
 List<Loan> searchAcrossAgencies(@Param("name") String name,@Param("document") String document);
 @Query("select coalesce(sum(l.outstandingPrincipal),0) from Loan l where l.client.id=:id and l.status='ACTIVO'") java.math.BigDecimal pendingCapital(@Param("id") Long id);
 @Query("select coalesce(sum(l.outstandingPrincipal),0) from Loan l where l.client.dni=:dni and l.status='ACTIVO'") java.math.BigDecimal pendingCapitalByDni(@Param("dni") String dni);
 @Query("select coalesce(sum(l.principal),0) from Loan l where l.responsibleDni=:dni and l.status='ACTIVO'") java.math.BigDecimal pendingOriginalCapitalByDni(@Param("dni") String dni);
 /** Cupo de la sucursal: suma de capital ORIGINAL de préstamos activos. */
 @Query("select coalesce(sum(l.principal),0) from Loan l where l.agency.id=:agencyId and l.status='ACTIVO'")
 java.math.BigDecimal activeOriginalCapitalByAgency(@Param("agencyId") Long agencyId);
 @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select l from Loan l where l.id=:id") Optional<Loan> findByIdForUpdate(@Param("id") Long id);
 @Query("select l from Loan l where l.client.id=:clientId order by l.id desc") List<Loan> findByClientIdOrderByIdDesc(@Param("clientId") Long clientId);
 @Query("select l from Loan l where l.client.id=:clientId and l.status=:status") List<Loan> findByClientIdAndStatus(@Param("clientId") Long clientId,@Param("status") String status);
 @Query("select l from Loan l where l.client.dni=:dni and l.status=:status") List<Loan> findByClientDniAndStatus(@Param("dni") String dni,@Param("status") String status);
 @Query("select l from Loan l where l.client.id=:clientId and l.agency.id=:agencyId order by l.id desc") List<Loan> findByClientAndAgency(@Param("clientId") Long clientId,@Param("agencyId") Long agencyId);
}
interface InstallmentRepository extends JpaRepository<Installment,Long>{

@Query("select i from Installment i where i.loan.id = :loanId order by i.number")
List<Installment> findByLoanIdOrderByNumber(@Param("loanId") Long loanId);

@Query("select i from Installment i where i.loan.id in :ids order by i.dueDate")
List<Installment> findByLoanIdInOrderByDueDate(@Param("ids") Collection<Long> ids);

 @Lock(LockModeType.PESSIMISTIC_WRITE)
 @Query("select i from Installment i join fetch i.loan where i.id=:id")
 Optional<Installment> findByIdForUpdate(@Param("id") Long id);
}
interface PaymentRepository extends JpaRepository<Payment,Long>{
 List<Payment> findAllByOrderByIdDesc();
 @Query("select p from Payment p where p.loan.id=:loanId order by p.paidAt desc")
 List<Payment> findByLoanIdOrderByPaidAtDesc(@Param("loanId") Long loanId);
 Optional<Payment> findFirstByMethodIgnoreCaseAndReferenceIgnoreCase(String method,String reference);
}
interface AllocationRepository extends JpaRepository<PaymentAllocation,Long>{
 List<PaymentAllocation> findByPayment_IdIn(Collection<Long> paymentIds);
}

interface CompanyRepository extends JpaRepository<Company,Long>{ Optional<Company> findByRuc(String ruc); }
interface DocumentLinkRepository extends JpaRepository<DocumentLink,Long>{ Optional<DocumentLink> findByDocumentNumber(String documentNumber); }



interface MercadoPagoOrderRepository
        extends JpaRepository<MercadoPagoOrder, Long> {

 Optional<MercadoPagoOrder> findByExternalReference(
         String externalReference
 );

 Optional<MercadoPagoOrder> findByMercadoPagoOrderId(
         String mercadoPagoOrderId
 );

 boolean existsByInstallment_IdAndStatusAndPaymentIsNull(
         Long installmentId, String status
 );

 Optional<MercadoPagoOrder>
 findFirstByInstallment_IdAndStatusInOrderByCreatedAtDesc(
         Long installmentId,
         Collection<String> statuses
 );

 // Bloquear por ID de Mercado Pago
 @Lock(LockModeType.PESSIMISTIC_WRITE)
 @Query("""
           select o from MercadoPagoOrder o
           where o.mercadoPagoOrderId = :orderId
           """)
 Optional<MercadoPagoOrder> findByOrderIdForUpdate(
         @Param("orderId") String orderId
 );

 // Bloquear por ID interno de la base de datos
 @Lock(LockModeType.PESSIMISTIC_WRITE)
 @Query("""
           select o from MercadoPagoOrder o
           where o.id = :id
           """)
 Optional<MercadoPagoOrder> findByIdForUpdate(
         @Param("id") Long id
 );
}


