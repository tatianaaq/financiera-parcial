import { useState } from 'react';
import { createPortal } from 'react-dom';
import { money } from '../../api/api';
import type { Installment, Loan } from '../../types/models';
import { loanIdentity } from '../../utils/loanIdentity';
import { Modal } from '../../components/Modal';
import './ContratoPrestamo.css';

type Props = { loan: Loan; rows: Installment[]; onClose: () => void };

type ContractClause = { title: string; body: string };

const formatearFecha = (value: string) => {
  if (!value) return 'No registrada';
  const match = value.match(/^(\d{4})-(\d{2})-(\d{2})/);
  if (!match) return value;
  return new Intl.DateTimeFormat('es-PE', { day: '2-digit', month: 'long', year: 'numeric', timeZone: 'UTC' })
    .format(new Date(Date.UTC(Number(match[1]), Number(match[2]) - 1, Number(match[3]), 12)));
};
const hoyEnLima = () => new Intl.DateTimeFormat('es-PE', { day: '2-digit', month: 'long', year: 'numeric', timeZone: 'America/Lima' }).format(new Date());
const nroPrestamo = (id: number) => `PR-${String(id).padStart(6, '0')}`;
const tasa = (valor?: number) => valor == null ? 'No consta' : `${(valor * 100).toLocaleString('es-PE', { maximumFractionDigits: 2 })} %`;
const soloDigitos = (valor: string, longitud: number) => valor.replace(/\D/g, '').slice(0, longitud);

/**
 * Plantilla orientada a impresión basada en "Contrato de Préstamo Personal" del equipo.
 * Se trata de un BORRADOR: imprimir no registra una firma ni genera aceptación legal.
 * Datos financieros: préstamo y cuotas de la API; datos legales del prestamista: introducción manual.
 * La persona que lo utilice debe verificar el mandato de representación de empresas (RUC 20).
 */
export function ContratoPrestamo({ loan, rows, onClose }: Props) {
  const id = loanIdentity(loan);
  const [entidad, setEntidad] = useState('');
  const [rucEntidad, setRucEntidad] = useState('');
  const [domicilioEntidad, setDomicilioEntidad] = useState('');
  const [representanteEntidad, setRepresentanteEntidad] = useState('');
  const [cargoEntidad, setCargoEntidad] = useState('');
  const [documentoEntidad, setDocumentoEntidad] = useState('');
  const [domicilioPrestatario, setDomicilioPrestatario] = useState('');
  const [telefonoPrestatario, setTelefonoPrestatario] = useState('');
  const [representanteCliente, setRepresentanteCliente] = useState(id.representative || '');
  const [dniRepresentanteCliente, setDniRepresentanteCliente] = useState(id.isRuc20 ? id.responsibleDni : '');
  const [cargoRepresentanteCliente, setCargoRepresentanteCliente] = useState('');
  const [lugar, setLugar] = useState(loan.agency);
  const [conformidad, setConformidad] = useState(false);

  const cuotasOrdenadas = [...rows].sort((a, b) => a.number - b.number);
  const capitalCuotas = cuotasOrdenadas.reduce((ac, row) => ac + Number(row.principal || 0), 0);
  const intereses = cuotasOrdenadas.reduce((ac, row) => ac + Number(row.interest || 0), 0);
  const total = capitalCuotas + intereses;
  const montoPrimeraCuota = cuotasOrdenadas.length ? Number(cuotasOrdenadas[0].principal) + Number(cuotasOrdenadas[0].interest) : 0;
  const cuotaVariable = cuotasOrdenadas.some(row => Math.abs(Number(row.principal) + Number(row.interest) - montoPrimeraCuota) > 0.01);
  const tipoContrato = id.isRuc20 ? 'Contrato de Préstamo a Persona Jurídica' : 'Contrato de Préstamo Personal';
  const numero = nroPrestamo(loan.id);
  const fechaFirma = hoyEnLima();
  const primerVencimiento = cuotasOrdenadas.length ? formatearFecha(cuotasOrdenadas[0].dueDate) : 'Sin cronograma';
  const ultimoVencimiento = cuotasOrdenadas.length ? formatearFecha(cuotasOrdenadas[cuotasOrdenadas.length - 1].dueDate) : 'Sin cronograma';
  const documentoCliente = id.document;
  const dniResponsable = id.responsibleDni;
  const representanteEmpresa = representanteCliente.trim() || '[REPRESENTANTE PENDIENTE]';

  const pendientes = [
    !entidad.trim() && 'razón social de la financiera',
    !/^\d{11}$/.test(rucEntidad) && 'RUC de 11 dígitos de la financiera',
    !domicilioEntidad.trim() && 'domicilio de la financiera',
    !representanteEntidad.trim() && 'representante de la financiera',
    !cargoEntidad.trim() && 'cargo del representante de la financiera',
    !/^\d{8}$/.test(documentoEntidad) && 'DNI del representante de la financiera',
    !domicilioPrestatario.trim() && 'domicilio del prestatario',
    !lugar.trim() && 'lugar de celebración',
    id.isRuc20 && !representanteCliente.trim() && 'representante de la empresa prestataria',
    id.isRuc20 && !/^\d{8}$/.test(dniRepresentanteCliente) && 'DNI del representante de la empresa',
    id.isRuc20 && !cargoRepresentanteCliente.trim() && 'cargo del representante de la empresa',
    loan.annualRate == null && 'TEA registrada en el préstamo',
    !cuotasOrdenadas.length && 'cronograma del préstamo',
    !conformidad && 'confirmación de revisión',
  ].filter(Boolean) as string[];
  const imprimirHabilitado = pendientes.length === 0;

  const descripcionCliente = id.isRuc20
    ? `${id.name}, identificada con ${documentoCliente}, con domicilio en ${domicilioPrestatario || '[DOMICILIO]'}, representada por ${representanteEmpresa}, identificado(a) con DNI N.° ${dniRepresentanteCliente || '[DNI]'}, en su calidad de ${cargoRepresentanteCliente || '[CARGO]'}, cuya representación y facultades deben verificarse antes de la firma`
    : `${id.name}, identificado(a) con ${documentoCliente}${id.isRuc ? ` y DNI N.° ${dniResponsable}` : ''}, con domicilio en ${domicilioPrestatario || '[DOMICILIO]'}${telefonoPrestatario ? ` y celular ${telefonoPrestatario}` : ''}`;

  const clausulas: ContractClause[] = [
    {
      title: 'Objeto del contrato',
      body: `Por el presente contrato, LA FINANCIERA otorga a EL PRESTATARIO un préstamo por ${money(loan.principal)}. EL PRESTATARIO se compromete expresamente a devolver el capital y pagar los intereses convenidos conforme a las fechas e importes detallados en el cronograma de pagos, que forma parte integrante del presente documento.`,
    },
    {
      title: 'Desembolso y conformidad',
      body: `El sistema registra como fecha de desembolso el ${formatearFecha(loan.disbursedAt)}. La entrega efectiva de los fondos deberá acreditarse con su constancia correspondiente. Al firmar, EL PRESTATARIO declara haber recibido y revisado la información relativa a las condiciones económicas y el cronograma anexo.`,
    },
    {
      title: 'Obligación de pago',
      body: `EL PRESTATARIO asume la obligación de pagar ${cuotasOrdenadas.length} cuotas en las fechas señaladas en el cronograma anexo, desde el ${primerVencimiento} hasta el ${ultimoVencimiento}. Cada abono deberá quedar registrado, con su fecha, importe y aplicación a capital e intereses. La firma de este documento expresa el compromiso de cumplimiento de las obligaciones de pago aquí detalladas.`,
    },
    {
      title: 'Pagos adelantados o anticipados',
      body: 'EL PRESTATARIO podrá solicitar pagos anticipados totales o parciales. El sistema deberá reflejar el importe recibido y la actualización de capital e intereses que corresponda conforme a las normas aplicables y a las condiciones pactadas, y la entidad entregará constancia de la operación.',
    },
    {
      title: 'Nuevas operaciones de crédito',
      body: 'La suscripción de este contrato no implica aprobación automática de nuevas operaciones. Cualquier préstamo posterior, aun en otra agencia, estará sujeto a una nueva evaluación y al límite nacional de exposición que la entidad tenga aprobado y vigente para el cliente.',
    },
    {
      title: 'Incumplimiento',
      body: 'Ante un atraso, LA FINANCIERA podrá gestionar la cobranza por medios permitidos. La existencia, tasa y cálculo de cualquier interés moratorio, comisión o cargo adicional deberán haber sido previamente informados y pactados cuando corresponda, y ajustarse a la normativa aplicable. Este documento no establece por sí solo una penalidad adicional.',
    },
    {
      title: 'Veracidad y documentos',
      body: 'EL PRESTATARIO declara que los datos entregados para su identificación y evaluación son veraces. Tratándose de una persona jurídica, quien suscribe en su representación declara contar con facultades suficientes, las cuales deberán ser comprobadas documentalmente por LA FINANCIERA antes de formalizar el préstamo.',
    },
    {
      title: 'Tratamiento de datos personales',
      body: 'La información personal vinculada al crédito será tratada conforme a la legislación aplicable y a la información de privacidad comunicada por LA FINANCIERA. Este contrato no sustituye los avisos ni las autorizaciones específicas que resulten exigibles.',
    },
    {
      title: 'Domicilios y comunicaciones',
      body: 'Para comunicaciones vinculadas al préstamo, las partes señalan los domicilios identificados en la comparecencia. Cualquier modificación deberá comunicarse a la contraparte por un medio verificable. Las reglas de competencia y protección del consumidor aplicables prevalecerán sobre cualquier acuerdo contrario.',
    },
    {
      title: 'Aceptación y entrega de copia',
      body: 'Las partes manifiestan su conformidad con las condiciones expresamente detalladas al suscribir el contrato. EL PRESTATARIO reconoce su compromiso de pago conforme al cronograma anexo y deberá recibir un ejemplar íntegro del contrato, su información económica complementaria y el cronograma.',
    },
  ];

  function encabezado(pagina: string, completo = false) {
    return <header className={`contrato-pagina-cabecera ${completo ? 'contrato-pagina-principal' : ''}`}>
      <div className="contrato-marca"><span className="contrato-marca-icono">F</span><span><strong>Financiera</strong><small>Gestión de créditos</small></span></div>
      <div className="contrato-nombre-corto">{completo ? '' : tipoContrato}</div>
      {completo && <div className="contrato-titulo-principal"><h1>{tipoContrato}</h1><p><strong>N.º {numero}</strong> · {lugar || '[CIUDAD]'}, {fechaFirma}</p></div>}
      <span className="contrato-pagina-etiqueta">{pagina}</span>
    </header>;
  }

  function pie(pagina: string) {
    return <footer className="contrato-pagina-pie"><span>Financiera · Gestión de créditos</span><span>Contrato N.º {numero}</span><span>{pagina}</span></footer>;
  }

  function clausula(num: number) {
    const c = clausulas[num - 1];
    return <section className="contrato-clausula" key={num}><div className="contrato-clausula-encabezado"><span className="contrato-numero-clausula">{num}</span><span className="contrato-clausula-rotulo">CLÁUSULA {['PRIMERA', 'SEGUNDA', 'TERCERA', 'CUARTA', 'QUINTA', 'SEXTA', 'SÉPTIMA', 'OCTAVA', 'NOVENA', 'DÉCIMA'][num - 1]}</span><b>{c.title}</b></div><p>{c.body}</p></section>;
  }

  const documento = (
    <article className="contrato-impresion" aria-label="Contrato imprimible, pendiente de firma">
      <section className="contrato-hoja">
        {encabezado('Página 1 de 3', true)}
        <div className="contrato-hoja-contenido">
          <h2>COMPARECENCIA DE LAS PARTES</h2>
          <p>Conste por el presente documento el {tipoContrato} que celebran, de una parte, <b>{entidad || '[RAZÓN SOCIAL DE LA FINANCIERA]'}</b>, identificada con RUC N.° {rucEntidad || '[RUC]'}, con domicilio en {domicilioEntidad || '[DOMICILIO]'}, con agencia en {loan.agency}, debidamente representada por {representanteEntidad || '[REPRESENTANTE]'}, identificado(a) con DNI N.° {documentoEntidad || '[DNI]'}, en su condición de {cargoEntidad || '[CARGO]'}, a quien se denominará <b>LA FINANCIERA</b>; y de la otra parte, <b>{descripcionCliente}</b>, a quien se denominará <b>EL PRESTATARIO</b>, en las siguientes condiciones:</p>
          <h2>CONDICIONES PARTICULARES DEL PRÉSTAMO</h2>
          <div className="contrato-condiciones">
            <p>Se registra el préstamo N.° <b>{numero}</b> por un monto de <b>{money(loan.principal)}</b>, con tasa efectiva anual (TEA) de <b>{tasa(loan.annualRate)}</b>. Su cancelación está programada en <b>{loan.installments} cuotas</b> cada 30 días conforme al cronograma anexo. {cuotaVariable ? 'Los importes de cada cuota figuran en el anexo.' : `La cuota programada es de ${money(montoPrimeraCuota)}.`} El desembolso consta con fecha <b>{formatearFecha(loan.disbursedAt)}</b>; el primer vencimiento será el <b>{primerVencimiento}</b> y el último el <b>{ultimoVencimiento}</b>. Los intereses programados ascienden a <b>{money(intereses)}</b> y el total programado (capital e interés) asciende a <b>{money(total)}</b>.</p>
            <p className="contrato-nota-condiciones">TCEA, comisiones, seguros y gastos, de resultar aplicables: deben constar en una hoja resumen validada y entregada junto con el contrato. Esta plantilla no presupone importes no registrados.</p>
          </div>
          {clausula(1)}
          {clausula(2)}
        </div>
        {pie('Página 1 de 3')}
      </section>
      <section className="contrato-hoja">
        {encabezado('Página 2 de 3')}
        <div className="contrato-hoja-contenido contrato-hoja-clausulas">{[3, 4, 5, 6, 7].map(clausula)}</div>
        {pie('Página 2 de 3')}
      </section>
      <section className="contrato-hoja">
        {encabezado('Página 3 de 3')}
        <div className="contrato-hoja-contenido contrato-hoja-firma">
          {[8, 9, 10].map(clausula)}
          <p className="contrato-fecha-firma">En señal de conformidad, las partes suscriben el presente documento en <b>{lugar || '[CIUDAD]'}</b>, el día ______ del mes de __________________ del año ______.</p>
          <div className="contrato-firmantes">
            <div className="contrato-firmante"><div className="contrato-huella">Huella</div><div className="contrato-firma-linea"/><strong>EL PRESTATARIO</strong><span>{id.isRuc20 ? representanteEmpresa : id.name}</span><span>{id.isRuc20 ? `DNI ${dniRepresentanteCliente}` : documentoCliente}</span><small>Firma y huella</small>{id.isRuc20 && <small>En representación de {id.name}</small>}</div>
            <div className="contrato-firmante"><div className="contrato-huella contrato-huella-fantasma"/><div className="contrato-firma-linea"/><strong>LA FINANCIERA</strong><span>{representanteEntidad || '[REPRESENTANTE]'}</span><span>DNI {documentoEntidad || '[DNI]'}</span><small>{cargoEntidad || '[CARGO]'} · Firma</small></div>
          </div>
          <p className="contrato-anexo-aviso"><strong>ANEXO A</strong> Cronograma de pagos del préstamo N.° {numero}.</p>
          <p className="contrato-generado">Documento preparado por el Sistema de Gestión de Créditos. <b>BORRADOR SIN FIRMA</b>: la impresión no acredita aceptación ni entrega efectiva de fondos.</p>
        </div>
        {pie('Página 3 de 3')}
      </section>
      <section className="contrato-hoja contrato-anexo-hoja">
        {encabezado('Anexo A')}
        <div className="contrato-hoja-contenido">
          <h2>ANEXO A · CRONOGRAMA DE PAGOS</h2>
          <p>Préstamo N.° {numero} · {id.name} · {documentoCliente}</p>
          <table className="contrato-tabla"><thead><tr><th>Cuota</th><th>Vencimiento</th><th>Capital</th><th>Interés</th><th>Total</th></tr></thead><tbody>{cuotasOrdenadas.map(row => <tr key={row.id}><td>{row.number}</td><td>{formatearFecha(row.dueDate)}</td><td>{money(row.principal)}</td><td>{money(row.interest)}</td><td>{money(Number(row.principal) + Number(row.interest))}</td></tr>)}</tbody><tfoot><tr><th colSpan={2}>Total programado</th><th>{money(capitalCuotas)}</th><th>{money(intereses)}</th><th>{money(total)}</th></tr></tfoot></table>
          <p className="contrato-anexo-advertencia">El detalle corresponde al cronograma consultado al generar este borrador. Cualquier modificación contractual o reprogramación debe documentarse y reflejarse en la versión vigente.</p>
        </div>
        {pie('Anexo A')}
      </section>
    </article>
  );

  return <>
    <Modal title={`Contrato de préstamo ${numero}`} modalClassName="contrato-modal" close={onClose}>
      <div className="contrato-editor">
        <p className="contrato-resumen">Contrato con compromiso de pago, cláusulas, firmas y cronograma anexo, basado en tu PDF. <b>Se imprime como borrador pendiente de suscripción</b>; no altera el préstamo ni guarda firmas en Supabase.</p>
        <div className="contrato-formulario">
          <label>Razón social de la financiera *<input value={entidad} onChange={e => setEntidad(e.target.value)} maxLength={180} placeholder="Nombre legal completo" /></label>
          <label>RUC de la financiera *<input value={rucEntidad} onChange={e => setRucEntidad(soloDigitos(e.target.value, 11))} inputMode="numeric" maxLength={11} placeholder="11 dígitos" /></label>
          <label>Domicilio de la financiera *<input value={domicilioEntidad} onChange={e => setDomicilioEntidad(e.target.value)} maxLength={240} /></label>
          <label>Representante de la financiera *<input value={representanteEntidad} onChange={e => setRepresentanteEntidad(e.target.value)} maxLength={160} /></label>
          <label>DNI del representante de la financiera *<input value={documentoEntidad} onChange={e => setDocumentoEntidad(soloDigitos(e.target.value, 8))} inputMode="numeric" maxLength={8} /></label>
          <label>Cargo del representante de la financiera *<input value={cargoEntidad} onChange={e => setCargoEntidad(e.target.value)} maxLength={80} /></label>
          <label>Domicilio del prestatario *<input value={domicilioPrestatario} onChange={e => setDomicilioPrestatario(e.target.value)} maxLength={250} /></label>
          <label>Teléfono del prestatario (opcional)<input value={telefonoPrestatario} onChange={e => setTelefonoPrestatario(soloDigitos(e.target.value, 12))} inputMode="tel" /></label>
          {id.isRuc20 && <>
            <label>Nombre del representante de la empresa *<input value={representanteCliente} onChange={e => setRepresentanteCliente(e.target.value)} maxLength={160} /></label>
            <label>DNI del representante de la empresa *<input value={dniRepresentanteCliente} onChange={e => setDniRepresentanteCliente(soloDigitos(e.target.value, 8))} inputMode="numeric" maxLength={8} /></label>
            <label>Cargo del representante de la empresa *<input value={cargoRepresentanteCliente} onChange={e => setCargoRepresentanteCliente(e.target.value)} maxLength={80} placeholder="Gerente / apoderado" /></label>
          </>}
          <label>Lugar de suscripción *<input value={lugar} onChange={e => setLugar(e.target.value)} maxLength={100} /></label>
        </div>
        <div className="contrato-vista-previa"><p className="contrato-vista-titulo">Vista previa · 3 páginas de cláusulas y anexo</p>{documento}</div>
        <label className="contrato-revision"><input type="checkbox" checked={conformidad} onChange={e => setConformidad(e.target.checked)} /> Revisé nombres, representación, TEA, cronograma y datos del préstamo. Comprendo que debe aprobarse jurídicamente y firmarse antes de usarse como contrato definitivo.</label>
        <div className="contrato-acciones"><button type="button" className="secondary" onClick={onClose}>Cerrar</button><button type="button" className="primary" disabled={!imprimirHabilitado} onClick={() => window.print()}>Imprimir / Guardar PDF</button></div>
        {!!pendientes.length && <p className="contrato-ayuda">Pendiente para imprimir: {pendientes.join(', ')}.</p>}
      </div>
    </Modal>
    {createPortal(documento, document.body)}
  </>;
}
