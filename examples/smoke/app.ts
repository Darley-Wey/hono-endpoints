import { Hono as App } from 'hono'
import legacy from './app.cjs'
import { items as inventory } from './routes/items.mjs'

const child = new App().basePath('/v1')
child.route('/items', inventory)
child.get('/health', (c) => c.text('healthy'))

export const app = new App()
  .route('/child', child)
  .route('/mirror', inventory)
  .route('/', legacy)
  .get('/hono-smoke/esm', (c) => c.text('hello'))
  .post('/hono-smoke/items', (c) => c.json({ ok: true }))

// Hono already copied the child's route table at the mount above.
child.get('/late', (c) => c.text('registered after mount'))

export type AppType = typeof app
