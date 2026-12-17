import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import { Hono } from 'hono'
import { app } from './app.ts'
import {
  createMirrorItem,
  createSmokeItem,
  fetchChildHealth,
  fetchChildItem,
  fetchCjs,
  fetchEsm,
  fetchMirrorFile,
  fetchMirrorItem,
  fetchMirrorItemFixed,
  optionsMirror,
} from './clients/fetch-client.ts'
import { callShadowedHc, hcWithType, runHcSmoke } from './clients/hc-client.ts'
import { runProxySmoke } from './clients/proxy-client.ts'
import { runTestingClientSmoke } from './clients/testing-client.ts'

const expected = JSON.parse(await readFile(new URL('./expected-routes.json', import.meta.url), 'utf8'))

test('the Hono route table matches the Endpoints fixture', () => {
  const declared = app.routes
    .filter((route) => route.method !== 'ALL') // Middleware also appears in Hono's route table.
    .map((route) => `${route.method} ${route.path}`)
  assert.deepEqual(declared.sort(), Object.values(expected).flatMap(Object.keys).sort())
})

for (const [source, routes] of Object.entries(expected)) {
  for (const [signature, status] of Object.entries(routes)) {
    test(signature, async () => {
      const [method, pattern] = signature.split(' ')
      const path = pattern.replace(':id', '42').replace('*', 'docs/readme')
      const body = method === 'POST' ? { name: 'notebook' } : undefined
      const response = await app.request(path, {
        method,
        headers: body && { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      })
      assert.equal(response.status, status)
      if (source === 'routes/items.mjs') assert.equal(response.headers.get('X-Smoke-Router'), 'items')
      if (method === 'GET' && pattern.endsWith('/:id')) assert.deepEqual(await response.json(), { id: '42' })
      if (pattern.endsWith('/*')) assert.equal(await response.text(), path)
      if (status === 201) assert.deepEqual(await response.json(), body)
    })
  }
}

test('HEAD uses the GET handler and omits the response body', async () => {
  const response = await app.request('/mirror/42', { method: 'HEAD' })
  assert.equal(response.status, 200)
  assert.equal(response.headers.get('X-Smoke-Router'), 'items')
  assert.equal(await response.text(), '')
})

test('the earlier mount does not serve later registrations or unprefixed child paths', async () => {
  for (const path of ['/child/v1/late', '/items/42', '/child/hono-smoke/esm']) {
    assert.equal((await app.request(path)).status, 404, path)
  }
})

test('self-mounts copy the routes registered at each mount and retain the original routes', async () => {
  const router = new Hono().get('/health', (c) => c.text('ok'))
  router.route('/copy', router)
  router.post('/late', (c) => c.text('late'))
  router.route('/second', router)
  for (const path of ['/health', '/copy/health', '/second/health', '/second/copy/health']) {
    assert.equal((await router.request(path)).status, 200, path)
  }
  assert.equal((await router.request('/copy/late', { method: 'POST' })).status, 404)
  assert.equal((await router.request('/second/late', { method: 'POST' })).status, 200)
})

test('fetch client calls exercise the Hono app routes end to end', async () => {
  const originalFetch = globalThis.fetch
  globalThis.fetch = (input, init) => app.request(input, init)
  try {
    assert.equal(await (await fetchEsm()).text(), 'hello')
    assert.deepEqual(await (await createSmokeItem()).json(), { ok: true })
    assert.equal(await (await fetchCjs()).text(), 'hello')
    assert.equal(await (await fetchChildHealth()).text(), 'healthy')
    assert.deepEqual(await (await fetchMirrorItemFixed()).json(), { id: '42' })
    assert.deepEqual(await (await fetchMirrorItem('77')).json(), { id: '77' })
    assert.deepEqual(await (await fetchChildItem()).json(), { id: '42' })

    const created = await createMirrorItem('notebook')
    assert.equal(created.status, 201)
    assert.deepEqual(await created.json(), { name: 'notebook' })

    const allowed = await optionsMirror()
    assert.equal(allowed.status, 204)
    assert.equal(allowed.headers.get('Allow'), 'POST, OPTIONS')

    assert.equal(await (await fetchMirrorFile()).text(), '/mirror/files/docs/readme')
  } finally {
    globalThis.fetch = originalFetch
  }
})

test('hc client calls, helpers, and shadowed symbol behave as expected', async () => {
  const client = hcWithType('http://localhost:3000', {
    fetch: (input, init) => app.request(input, init),
  })
  const result = await runHcSmoke(client)
  assert.equal(await result.esm.text(), 'hello')
  assert.equal(await result.cjs.text(), 'hello')
  assert.deepEqual(await result.smokeItem.json(), { ok: true })
  assert.equal(await result.health.text(), 'healthy')
  assert.deepEqual(await result.childItem.json(), { id: '42' })
  assert.deepEqual(await result.mirrorItem.json(), { id: '42' })
  assert.equal(await result.replaced.text(), 'replaced 42')
  assert.equal(await result.updated.text(), 'updated 42')
  assert.equal(result.removed.status, 204)
  assert.equal(result.created.status, 201)
  assert.deepEqual(await result.created.json(), { name: 'notebook' })
  assert.equal(result.allowed.status, 204)
  assert.equal(result.mirrorPath, '/mirror/42')
  assert.equal(result.mirrorUrl.toString(), 'http://localhost:3000/mirror/42')
  assert.equal(await callShadowedHc(), 'shadowed')
})

test('AppClient proxy forwards requests and builds paths via the declared contract', async () => {
  const send = async ({ path, method, body, query }) => {
    const search = query ? `?${new URLSearchParams(query).toString()}` : ''
    return app.request(`${path}${search}`, {
      method,
      headers: body !== undefined ? { 'Content-Type': 'application/json' } : undefined,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    })
  }
  const result = await runProxySmoke(send)
  assert.equal(await result.esm.text(), 'hello')
  assert.equal(await result.health.text(), 'healthy')
  assert.deepEqual(await result.item.json(), { id: '42' })
  assert.equal(result.created.status, 201)
  assert.deepEqual(await result.created.json(), { name: 'notebook' })
  assert.equal(result.allowed.status, 204)
  assert.equal(result.removed.status, 204)
  assert.equal(result.itemPath, '/mirror/42')
})

test('testClient and app.request helpers invoke mounted routes directly', async () => {
  const result = await runTestingClientSmoke('42')
  assert.equal(await result.rpcEsm.text(), 'hello')
  assert.deepEqual(await result.rpcMirror.json(), { id: '42' })
  assert.equal(result.rpcItemsCreate.status, 201)
  assert.deepEqual(await result.rpcItemsCreate.json(), { name: 'notebook' })
  assert.deepEqual(await result.rpcItemsGet.json(), { id: '42' })
  assert.equal(await result.reqEsm.text(), 'hello')
  assert.deepEqual(await result.reqChild.json(), { id: '42' })
  assert.deepEqual(await result.reqMirrorTemplate.json(), { id: '42' })
  assert.equal(result.reqMirrorPost.status, 201)
  assert.deepEqual(await result.reqMirrorPost.json(), { name: 'notebook' })
  assert.deepEqual(await result.reqSubRouter.json(), { id: '42' })
  assert.equal(result.ignored, '/hono-smoke/esm')
})
