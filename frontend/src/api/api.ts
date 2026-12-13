export class ApiError extends Error {
  status: number;
  fieldErrors: Record<string, string>;
  constructor(message: string, status: number, fieldErrors: Record<string, string> = {}) {
    super(message); this.status = status; this.fieldErrors = fieldErrors;
  }
}

let credentials = sessionStorage.getItem('loan-auth') || '';
export function setCredentials(value: string) { credentials = value; }
export function getCredentials() { return credentials; }

const API_BASE_URL = (import.meta.env.VITE_API_BASE_URL || '').replace(/\/+$/, '');

export async function api<T>(path: string, options: RequestInit = {}): Promise<T> {
  const isFormData = typeof FormData !== 'undefined' && options.body instanceof FormData;
  const response = await fetch(`${API_BASE_URL}/api${path}`, {
    ...options,
    headers: { ...(options.body && !isFormData ? { 'Content-Type': 'application/json' } : {}), ...(credentials ? { Authorization: `Basic ${credentials}` } : {}), ...options.headers },
  });
  if (response.status === 401) {
    sessionStorage.removeItem('loan-auth'); sessionStorage.removeItem('loan-me'); setCredentials('');
    window.dispatchEvent(new Event('loan-session-expired'));
    throw new ApiError('Credenciales inválidas o sesión expirada.', 401);
  }
  const contentType = response.headers.get('content-type') || '';
  const data: Record<string, unknown> = contentType.includes('application/json')
    ? await response.json().catch(() => ({}))
    : {};
  if (!response.ok) {
    const fallbacks: Record<number, string> = {
      403: 'Acceso denegado por el backend. Revisa el rol y la agencia de tu usuario, y consulta la pestaña Response de Network.',
      404: 'La información solicitada no se encontró.',
      502: 'No se pudo conectar correctamente con el backend (HTTP 502). Verifica que Spring Boot esté respondiendo en el puerto configurado y reinicia Vite para cargar el proxy local.',
      503: 'El servicio no está disponible o no se configuró su credencial.',
    };
    const message = typeof data.error === 'string' ? data.error : typeof data.message === 'string' ? data.message : (fallbacks[response.status] || `La solicitud falló (HTTP ${response.status}).`);
    const fieldErrors = data.fieldErrors && typeof data.fieldErrors === 'object' && !Array.isArray(data.fieldErrors)
      ? data.fieldErrors as Record<string, string> : {};
    throw new ApiError(message, response.status, fieldErrors);
  }
  return data as T;
}

export const money = (value: number | string | null | undefined) => `S/ ${Number(value || 0).toLocaleString('es-PE', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
export const esc = (value: unknown) => String(value ?? '');
