/// <reference types="vite/client" />

interface ImportMetaEnv {
  readonly VITE_TRANSFER_BANK?: string;
  readonly VITE_TRANSFER_ACCOUNT?: string;
  readonly VITE_TRANSFER_CCI?: string;
  readonly VITE_TRANSFER_HOLDER?: string;
  readonly VITE_API_BASE_URL?: string;
  readonly VITE_MERCADOPAGO_PUBLIC_KEY?: string;
}

interface ImportMeta {
  readonly env: ImportMetaEnv;
}
