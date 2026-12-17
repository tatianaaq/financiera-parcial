package pe.financiera.prestamos;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDate;

@Entity @Table(name="agencies") class Agency {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
 @Column(nullable=false,unique=true) String name;
 boolean enabled=true;
 Agency(){} Agency(String name){this.name=name;}
 public Long getId(){return id;}
 public String getName(){return name;}
}
@Entity @Table(name="app_users",uniqueConstraints=@UniqueConstraint(name="uk_user_agency_role",columnNames={"agency_id","role"})) class AppUser {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
 @Column(nullable=false,unique=true) String username;
 @Column(nullable=false) String password;
 @Column(nullable=false) String role;
 @ManyToOne(fetch=FetchType.EAGER) Agency agency;
 boolean enabled=true;
 AppUser(){}
 AppUser(String u,String p,String r,Agency a){username=u;password=p;role=r;agency=a;}
 public Long getId(){return id;}
 public String getUsername(){return username;}
 public String getRole(){return role;}
 public Agency getAgency(){return agency;}
 public Long getAgencyId(){return agency!=null?agency.id:null;}
}
@Entity @Table(name="clients",uniqueConstraints={@UniqueConstraint(name="uk_client_agency_dni",columnNames={"agency_id","dni"}),@UniqueConstraint(name="uk_client_dni_global",columnNames={"dni"})}) class Client {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
 @ManyToOne(fetch=FetchType.LAZY) Agency agency;
 @Column(nullable=false,length=8) String dni;
 @Column(nullable=false) String names;
 @Column(nullable=false) String surnames;
 String phone; String address;
 @Column(length=80) String department;
 @Column(length=80) String province;
 @Column(length=80) String district;
 @Column(length=6) String ubigeo;
 @Column(name="address_reference",length=200) String addressReference;
 LocalDate registeredAt=LocalDate.now(); boolean active=true;
 Client(){}
}
@Entity @Table(name="loans") class Loan {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
 @ManyToOne(optional=false) Client client;
 @ManyToOne(optional=false) Agency agency;
 @ManyToOne(optional=false) AppUser createdBy;
 // El cliente es SIEMPRE el DNI responsable para el control nacional de riesgo.
 @Column(name="document_type",nullable=false,length=5) String documentType="DNI";
 @Column(name="borrower_document",nullable=false,length=11) String borrowerDocument;
 @Column(name="responsible_dni",nullable=false,length=8) String responsibleDni;
 @Column(name="borrower_name",length=255) String borrowerName;
 @Column(name="representative_name",length=180) String representativeName;
 @Column(name="representative_role",length=120) String representativeRole;
 @ManyToOne @JoinColumn(name="company_id") Company company;
 @ManyToOne @JoinColumn(name="document_link_id") DocumentLink documentLink;
 BigDecimal principal; BigDecimal outstandingPrincipal; BigDecimal annualRate=new BigDecimal("0.30");
 int installments; boolean insurance; LocalDate disbursedAt;
 /** Marca temporal de aceptación comunicada por el asesor; no es firma contractual. */
 @Column(name="acceptance_recorded_at") java.time.Instant acceptanceRecordedAt;
 @Column(nullable=false) String status="ACTIVO";
 Loan(){}
 @PrePersist void ensureLegacyDniIdentity(){
  if(client!=null){
   if(documentType==null)documentType="DNI";
   if(borrowerDocument==null)borrowerDocument=client.dni;
   if(responsibleDni==null)responsibleDni=client.dni;
   if(borrowerName==null)borrowerName=client.names+" "+client.surnames;
  }
 }
 public Long getId(){return id;}
 public Agency getAgency(){return agency;}
 public Long getAgencyId(){return agency!=null?agency.id:null;}
 public AppUser getCreatedBy(){return createdBy;}
 public BigDecimal getPrincipal(){return principal;}
 public BigDecimal getOutstandingPrincipal(){return outstandingPrincipal;}
 public void setOutstandingPrincipal(BigDecimal v){this.outstandingPrincipal=v;}
 public BigDecimal getPrincipalBalance(){return outstandingPrincipal;}
 public void setPrincipalBalance(BigDecimal v){this.outstandingPrincipal=v;}
 public String getStatus(){return status;}
 public void setStatus(String status){this.status=status;}
}
@Entity @Table(name="installments") class Installment {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
 @ManyToOne(optional=false) Loan loan;
 int number; LocalDate dueDate;
 BigDecimal principalDue, interestDue, insuranceDue;
 BigDecimal principalPaid=BigDecimal.ZERO, interestPaid=BigDecimal.ZERO, insurancePaid=BigDecimal.ZERO;
 @Column(nullable=false) boolean lateFeeEnabled=true;
 @Column(nullable=false) BigDecimal lateFeeBalance=BigDecimal.ZERO;
 @Column(nullable=false) BigDecimal lateFeePaid=BigDecimal.ZERO;
 LocalDate lateFeeResumeOn;
 String status="PENDIENTE";
 Installment(){}
 BigDecimal outstanding(){
  return outstandingOn(LoanCalendar.todayInLima());
 }
 BigDecimal outstandingOn(LocalDate date){
  return scheduledOutstanding().add(InstallmentLateFee.pending(this,date));
 }
 BigDecimal scheduledOutstanding(){
  BigDecimal pDue=principalDue!=null?principalDue:BigDecimal.ZERO;
  BigDecimal pPaid=principalPaid!=null?principalPaid:BigDecimal.ZERO;
  BigDecimal iDue=interestDue!=null?interestDue:BigDecimal.ZERO;
  BigDecimal iPaid=interestPaid!=null?interestPaid:BigDecimal.ZERO;
  BigDecimal sDue=insuranceDue!=null?insuranceDue:BigDecimal.ZERO;
  BigDecimal sPaid=insurancePaid!=null?insurancePaid:BigDecimal.ZERO;
  return pDue.subtract(pPaid).add(iDue.subtract(iPaid)).add(sDue.subtract(sPaid));
 }
 public Long getId(){return id;}
 public Loan getLoan(){return loan;}
 public Long getLoanId(){return loan!=null?loan.id:null;}
 public int getNumber(){return number;}
 public LocalDate getDueDate(){return dueDate;}
 public BigDecimal getPrincipalDue(){return principalDue!=null?principalDue:BigDecimal.ZERO;}
 public BigDecimal getInterestDue(){return interestDue!=null?interestDue:BigDecimal.ZERO;}
 public BigDecimal getInsuranceDue(){return insuranceDue!=null?insuranceDue:BigDecimal.ZERO;}
 public BigDecimal getPrincipalPaid(){return principalPaid!=null?principalPaid:BigDecimal.ZERO;}
 public void setPrincipalPaid(BigDecimal v){this.principalPaid=v;}
 public BigDecimal getInterestPaid(){return interestPaid!=null?interestPaid:BigDecimal.ZERO;}
 public void setInterestPaid(BigDecimal v){this.interestPaid=v;}
 public BigDecimal getInsurancePaid(){return insurancePaid!=null?insurancePaid:BigDecimal.ZERO;}
 public void setInsurancePaid(BigDecimal v){this.insurancePaid=v;}
 public String getStatus(){return status;}
 public void setStatus(String status){this.status=status;}
}
@Entity @Table(name="payments",uniqueConstraints=@UniqueConstraint(name="uk_payment_method_reference",columnNames={"method","reference"})) class Payment {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
 @ManyToOne(optional=false) Loan loan;
 @ManyToOne(optional=false) AppUser registeredBy;
 LocalDate paidAt; BigDecimal amount; String method; String reference;
 @Column(name="cash_rounding_adjustment", nullable=false, precision=3, scale=2) BigDecimal cashRoundingAdjustment=BigDecimal.ZERO;
 @Column(columnDefinition="text") String receiptImageData;
 Payment(){}
 public Long getId(){return id;}
 public Loan getLoan(){return loan;}
 public void setLoan(Loan loan){this.loan=loan;}
 public Long getLoanId(){return loan!=null?loan.id:null;}
 public AppUser getRegisteredBy(){return registeredBy;}
 public void setRegisteredBy(AppUser registeredBy){this.registeredBy=registeredBy;}
 public LocalDate getPaidAt(){return paidAt;}
 public void setPaidAt(LocalDate paidAt){this.paidAt=paidAt;}
 public BigDecimal getAmount(){return amount;}
 public BigDecimal getCashRoundingAdjustment(){return cashRoundingAdjustment;}
 public void setAmount(BigDecimal amount){this.amount=amount;}
 public String getMethod(){return method;}
 public void setMethod(String method){this.method=method;}
 public String getPaymentMethod(){return method;}
 public void setPaymentMethod(String method){this.method=method;}
 public String getReference(){return reference;}
 public void setReference(String reference){this.reference=reference;}
 public String getReferenceCode(){return reference;}
 public void setReferenceCode(String reference){this.reference=reference;}
 public String getReceiptImageData(){return receiptImageData;}
 public void setReceiptImageData(String receiptImageData){this.receiptImageData=receiptImageData;}
}
@Entity @Table(name="payment_allocations") class PaymentAllocation {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
 @ManyToOne(optional=false) Payment payment;
 @ManyToOne(optional=false) Installment installment;
 BigDecimal principalAmount, interestAmount, insuranceAmount;
 @Column(nullable=false) BigDecimal lateFeeAmount=BigDecimal.ZERO;
 PaymentAllocation(){}
 public Long getId(){return id;}
 public Payment getPayment(){return payment;}
 public void setPayment(Payment payment){this.payment=payment;}
 public Installment getInstallment(){return installment;}
 public void setInstallment(Installment installment){this.installment=installment;}
 public BigDecimal getPrincipalAmount(){return principalAmount;}
 public void setPrincipalAmount(BigDecimal v){this.principalAmount=v;}
 public BigDecimal getInterestAmount(){return interestAmount;}
 public void setInterestAmount(BigDecimal v){this.interestAmount=v;}
 public BigDecimal getInsuranceAmount(){return insuranceAmount;}
 public void setInsuranceAmount(BigDecimal v){this.insuranceAmount=v;}
}

/** Cash tables are mapped so Hibernate-created test schemas match Flyway V6. */
@Entity @Table(name="cash_sessions") class CashSession {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
 @ManyToOne(optional=false) @JoinColumn(name="agency_id",nullable=false) Agency agency;
 @ManyToOne(optional=false) @JoinColumn(name="opened_by_id",nullable=false) AppUser openedBy;
 @Column(name="opened_at",nullable=false,columnDefinition="timestamp with time zone default current_timestamp") java.time.Instant openedAt;
 @Column(name="opening_amount",nullable=false,precision=15,scale=2) BigDecimal openingAmount;
 @Column(nullable=false,length=12) String status="OPEN";
 @ManyToOne @JoinColumn(name="closed_by_id") AppUser closedBy;
 @Column(name="closed_at") java.time.Instant closedAt;
 @Column(name="expected_amount",precision=15,scale=2) BigDecimal expectedAmount;
 @Column(name="counted_amount",precision=15,scale=2) BigDecimal countedAmount;
 @Column(name="difference_amount",precision=15,scale=2) BigDecimal differenceAmount;
 @Column(name="closing_note",length=500) String closingNote;
 CashSession(){}
}

@Entity @Table(name="cash_movements") class CashMovement {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
 @ManyToOne(optional=false) @JoinColumn(name="session_id",nullable=false) CashSession session;
 @ManyToOne(optional=false) @JoinColumn(name="recorded_by_id",nullable=false) AppUser recordedBy;
 @Column(name="created_at",nullable=false,columnDefinition="timestamp with time zone default current_timestamp") java.time.Instant createdAt;
 @Column(name="movement_type",nullable=false,length=20) String movementType;
 @Column(nullable=false,precision=15,scale=2) BigDecimal amount;
 @Column(nullable=false,length=500) String description;
 @Column(name="request_key",nullable=false,length=64,unique=true) String requestKey;
 CashMovement(){}
}

/** RUC20: persona jurídica prestataria, distinta del DNI usado para medir el riesgo. */
@Entity @Table(name="companies") class Company {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
 @Column(nullable=false,unique=true,length=11) String ruc;
 @Column(name="legal_name",nullable=false,length=255) String legalName;
 @Column(name="tax_status",length=50) String taxStatus;
 Company(){}
}
/** Vinculación comprobada por un asesor. Solo una identidad responsable por RUC en este flujo. */
@Entity @Table(name="document_links") class DocumentLink {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
 @Column(name="document_type",nullable=false,length=5) String documentType;
 @Column(name="document_number",nullable=false,unique=true,length=11) String documentNumber;
 @ManyToOne(optional=false) Client client;
 @ManyToOne Company company;
 @Column(name="representative_name",length=180) String representativeName;
 @Column(name="representative_role",length=120) String representativeRole;
 @Column(name="documents_reviewed",nullable=false) boolean documentsReviewed;
 @Column(name="checked_at",nullable=false) java.time.Instant checkedAt;
 @ManyToOne(optional=false) @JoinColumn(name="checked_by_id") AppUser checkedBy;
 DocumentLink(){}
}
