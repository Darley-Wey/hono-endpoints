import type { hc as __hc, InferRequestType, InferResponseType } from 'hono/client'
import type { HonoBase as __HonoBase } from 'hono/hono-base'

// Pre-emitted declaration matching a compiled backend package's bundled .d.ts output.
declare const app: __HonoBase<
  Record<string, never>,
  {
    '/child/v1/health': {
      $get: { input: {}; output: string; outputFormat: 'text'; status: 200 }
    }
    '/hono-smoke/esm': {
      $get: { input: {}; output: string; outputFormat: 'text'; status: 200 }
    }
    '/hono-smoke/items': {
      $post: { input: {}; output: { ok: boolean }; outputFormat: 'json'; status: 200 }
    }
    '/hono-smoke/cjs': {
      $get: { input: {}; output: string; outputFormat: 'text'; status: 200 }
    }
    '/child/v1/items/:id': {
      $get: { input: { param: { id: string } }; output: { id: string }; outputFormat: 'json'; status: 200 }
      $put: { input: { param: { id: string } }; output: string; outputFormat: 'text'; status: 200 }
      $patch: { input: { param: { id: string } }; output: string; outputFormat: 'text'; status: 200 }
      $delete: { input: { param: { id: string } }; output: null; outputFormat: 'body'; status: 204 }
    }
    '/child/v1/items/files/*': {
      $get: { input: {}; output: string; outputFormat: 'text'; status: 200 }
    }
    '/child/v1/items': {
      $post: { input: { json: { name: string } }; output: { name: string }; outputFormat: 'json'; status: 201 }
      $options: { input: {}; output: null; outputFormat: 'body'; status: 204 }
    }
    '/mirror/:id': {
      $get: { input: { param: { id: string } }; output: { id: string }; outputFormat: 'json'; status: 200 }
      $put: { input: { param: { id: string } }; output: string; outputFormat: 'text'; status: 200 }
      $patch: { input: { param: { id: string } }; output: string; outputFormat: 'text'; status: 200 }
      $delete: { input: { param: { id: string } }; output: null; outputFormat: 'body'; status: 204 }
    }
    '/mirror/files/*': {
      $get: { input: {}; output: string; outputFormat: 'text'; status: 200 }
    }
    '/mirror': {
      $post: { input: { json: { name: string } }; output: { name: string }; outputFormat: 'json'; status: 201 }
      $options: { input: {}; output: null; outputFormat: 'body'; status: 204 }
    }
  },
  '/'
>

export type AppType = typeof app
export default app

type __UnionToIntersection<U> = (
  U extends unknown ? (arg: U) => void : never
) extends (arg: infer I) => void
  ? I
  : never
type __RawSchema = AppType extends __HonoBase<any, infer S, any> ? S : never
export type AppSchema = __UnionToIntersection<__RawSchema>
export type AppClient = ReturnType<typeof __hc<AppType>>
export type { InferRequestType, InferResponseType }
