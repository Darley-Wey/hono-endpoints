import type {
  AppClient,
  InferRequestType,
  InferResponseType,
} from '../types/app-client.d.ts'

export type ProxyHttpMethod = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE' | 'OPTIONS' | 'HEAD'

export interface ProxyRequestArgs {
  param?: Record<string, string | number>
  query?: Record<string, string>
  json?: unknown
}

export interface ProxyRequest {
  path: string
  method: ProxyHttpMethod
  body?: unknown
  query?: Record<string, string>
}

export type ProxyTransport = (request: ProxyRequest) => Promise<Response>

const SUPPORTED_METHODS = new Set<string>(['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS', 'HEAD'])

function buildPath(segments: string[], args?: ProxyRequestArgs): string {
  const normalized = segments[segments.length - 1] === 'index' ? segments.slice(0, -1) : segments
  const resolved = normalized.map((segment) => {
    if (!segment.startsWith(':')) return segment
    const value = args?.param?.[segment.slice(1)]
    if (value === undefined) throw new Error(`Missing path param ${segment}`)
    return encodeURIComponent(String(value))
  })
  return `/${resolved.join('/')}`
}

function buildQueryString(query?: Record<string, string>): string {
  if (!query) return ''
  const encoded = new URLSearchParams(query).toString()
  return encoded ? `?${encoded}` : ''
}

function createProxy(segments: string[], send: ProxyTransport): unknown {
  return new Proxy(() => {}, {
    get(target, key) {
      if (typeof key !== 'string' || key === 'then') return undefined
      if (key === 'toString') return () => target.toString()
      if (key === 'valueOf') return () => target
      return createProxy([...segments, key], send)
    },
    apply(_target, _thisArg, rawArgs: [ProxyRequestArgs?]) {
      const last = segments[segments.length - 1] || ''
      if (!last.startsWith('$')) {
        throw new Error(`Invalid API call: /${segments.join('/')}`)
      }
      const action = last.slice(1)
      const args = rawArgs[0]
      const path = buildPath(segments.slice(0, -1), args)
      const query = args?.query
      if (action === 'path') {
        return `${path}${buildQueryString(query)}`
      }
      if (action === 'url') {
        return new URL(`${path}${buildQueryString(query)}`, 'http://localhost:3000')
      }
      const method = action.toUpperCase()
      if (!SUPPORTED_METHODS.has(method)) {
        throw new Error(`Unsupported proxy action ${last} (${path})`)
      }
      return send({
        path,
        method: method as ProxyHttpMethod,
        ...(args?.json !== undefined ? { body: args.json } : {}),
        ...(query !== undefined ? { query } : {}),
      })
    },
  })
}

const defaultTransport: ProxyTransport = ({ path, method, body, query }) =>
  fetch(`${path}${buildQueryString(query)}`, {
    method,
    ...(body !== undefined
      ? { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }
      : {}),
  })

export function createProxyClient(send: ProxyTransport = defaultTransport): AppClient {
  return createProxy([], send) as AppClient
}

export const proxyApi = createProxyClient()

export type ProxyCreateMirrorRequest = InferRequestType<typeof proxyApi.mirror.$post>
export type ProxyGetMirrorResponse = InferResponseType<AppClient['mirror'][':id']['$get']>

export async function runProxySmoke(send: ProxyTransport) {
  const api = createProxyClient(send)
  const castApi = createProxy([], send) as unknown as AppClient
  const { mirror } = api

  const esm = await api['hono-smoke'].esm.$get()
  const health = await api.child.v1.health.$get()
  const item = await api.mirror[':id'].$get({ param: { id: '42' } })
  const created = await api.mirror.$post({ json: { name: 'notebook' } })
  const allowed = await mirror.$options()
  const removed = await castApi.child.v1.items[':id'].$delete({ param: { id: '42' } })
  const itemPath = api.mirror[':id'].$path({ param: { id: '42' } })

  return { esm, health, item, created, allowed, removed, itemPath }
}
