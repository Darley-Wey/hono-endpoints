export async function fetchEsm() {
  return fetch('/hono-smoke/esm')
}

export async function createSmokeItem() {
  return fetch('/hono-smoke/items', { method: 'POST' })
}

export async function fetchCjs() {
  return fetch('http://localhost:3000/hono-smoke/cjs')
}

export async function fetchChildHealth() {
  return fetch('/child/v1/health')
}

export async function fetchMirrorItemFixed() {
  return fetch('/mirror/42')
}

export async function fetchMirrorItem(id: string) {
  return fetch(`/mirror/${id}`)
}

export async function fetchChildItem() {
  return fetch('/child/v1/items/42')
}

export async function createMirrorItem(name: string) {
  return fetch('/mirror', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ name }),
  })
}

export async function optionsMirror() {
  return fetch('/mirror', { method: 'OPTIONS' })
}

export async function fetchMirrorFile() {
  return fetch('/mirror/files/docs/readme')
}
