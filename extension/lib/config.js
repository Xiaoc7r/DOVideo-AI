// Keep API access aligned with the host granted by the manifest.
export const API_BASE = new URL(
  chrome.runtime?.getManifest().host_permissions[0] ?? 'http://127.0.0.1:9090',
).origin
export const WEB_HOME = chrome.runtime?.getManifest().homepage_url ?? 'http://localhost:5173/'
