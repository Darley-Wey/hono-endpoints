import { testClient } from 'hono/testing'
import { app } from '../app.ts'
import { items } from '../routes/items.mjs'

export const appTestClient = testClient(app)
export const itemsTestClient = testClient(items)

export async function runTestingClientSmoke(id = '42') {
  const rpcEsm = await appTestClient['hono-smoke'].esm.$get()
  const rpcMirror = await appTestClient.mirror[':id'].$get({ param: { id } })
  const rpcItemsCreate = await itemsTestClient.index.$post({ json: { name: 'notebook' } })
  const rpcItemsGet = await itemsTestClient[':id'].$get({ param: { id } })

  const reqEsm = await app.request('/hono-smoke/esm')
  const reqChild = await app.request('http://localhost:3000/child/v1/items/42')
  const reqMirrorTemplate = await app.request(`/mirror/${id}`)
  const reqMirrorPost = await app.request('/mirror', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ name: 'notebook' }),
  })
  const reqSubRouter = await items.request('/42')

  const fakeClient = { request: (path: string) => path }
  const ignored = fakeClient.request('/hono-smoke/esm')

  return {
    rpcEsm,
    rpcMirror,
    rpcItemsCreate,
    rpcItemsGet,
    reqEsm,
    reqChild,
    reqMirrorTemplate,
    reqMirrorPost,
    reqSubRouter,
    ignored,
  }
}
