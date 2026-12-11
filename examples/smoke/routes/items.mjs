import { Hono } from 'hono'

export const items = new Hono()
const router = items

router.use('*', async (c, next) => {
  await next()
  c.header('X-Smoke-Router', 'items')
})

/**
 * @summary Look up an item
 * @description Returns the identifier captured by the mounted route.
 * @tag Inventory
 */
router.get(
  '/:id',
  (c) => c.json({ id: c.req.param('id') })
)

router
  .get('/files/*', (c) => c.text(c.req.path))
  .post('/', async (c) => c.json(await c.req.json(), 201))
  .put('/:id', (c) => c.text(`replaced ${c.req.param('id')}`))
  .patch('/:id', (c) => c.text(`updated ${c.req.param('id')}`))
  .delete('/:id', (c) => c.body(null, 204))
  .options('/', (c) => {
    c.header('Allow', 'POST, OPTIONS')
    return c.body(null, 204)
  })
