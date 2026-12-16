import {
  hc,
  type ClientRequestOptions,
  type InferRequestType,
  type InferResponseType,
} from 'hono/client'
import type { AppType } from '../app.ts'

const sampleClient = hc<AppType>('')
export type SmokeHcClient = typeof sampleClient

export function hcWithType(baseUrl: string, options?: ClientRequestOptions): SmokeHcClient {
  return hc<AppType>(baseUrl, options)
}

export const smokeHc = hc<AppType>('http://localhost:3000')
export const sharedHc = hcWithType('http://localhost:3000')

export type CreateSmokeItemRequest = InferRequestType<typeof smokeHc['hono-smoke']['items']['$post']>
export type GetEsmResponse = InferResponseType<SmokeHcClient['hono-smoke']['esm']['$get']>
export type CreateMirrorRequest = InferRequestType<typeof smokeHc.mirror.$post>
export type GetMirrorResponse = InferResponseType<SmokeHcClient['mirror'][':id']['$get']>

export async function runHcSmoke(client: SmokeHcClient) {
  const mirror = client.mirror
  const { ':id': byId } = mirror
  const { $post: createMirror } = mirror

  const esm = await client['hono-smoke'].esm.$get()
  const cjs = await client['hono-smoke'].cjs.$get()
  const smokeItem = await client['hono-smoke'].items.$post()
  const health = await client.child.v1.health.$get()
  const childItem = await client.child.v1.items[':id'].$get({ param: { id: '42' } })
  const mirrorItem = await byId.$get({ param: { id: '42' } })
  const replaced = await mirror[':id'].$put({ param: { id: '42' } })
  const updated = await mirror[':id'].$patch({ param: { id: '42' } })
  const removed = await mirror[':id'].$delete({ param: { id: '42' } })
  const created = await createMirror({ json: { name: 'notebook' } })
  const allowed = await mirror.$options()
  const mirrorPath = mirror[':id'].$path({ param: { id: '42' } })
  const mirrorUrl = mirror[':id'].$url({ param: { id: '42' } })

  return {
    esm,
    cjs,
    smokeItem,
    health,
    childItem,
    mirrorItem,
    replaced,
    updated,
    removed,
    created,
    allowed,
    mirrorPath,
    mirrorUrl,
  }
}

export async function callShadowedHc() {
  function hc<T>(_baseUrl: string) {
    return {
      'hono-smoke': {
        esm: {
          $get: async () => 'shadowed',
        },
      },
    } as unknown as T
  }
  return hc<{ 'hono-smoke': { esm: { $get: () => Promise<string> } } }>('http://localhost:3000')[
    'hono-smoke'
  ].esm.$get()
}
