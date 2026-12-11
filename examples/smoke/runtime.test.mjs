import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import { Hono } from 'hono'
import { app } from './app.ts'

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
