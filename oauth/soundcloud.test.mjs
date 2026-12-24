import test from 'node:test'
import assert from 'node:assert/strict'
import { exchangeForm } from './soundcloud.mjs'

const redirect = 'io.exempale.xmp://oauth/soundcloud'
const request = {
  grant_type: 'authorization_code', client_id: 'sample', code: 'example',
  code_verifier: 'x'.repeat(43), redirect_uri: redirect
}
const exchange = fields => exchangeForm(new URLSearchParams(fields), 'sample', 'fixture')

test('forwards a PKCE exchange to the registered callback', () => {
  const form = exchange(request)
  assert.equal(form.get('redirect_uri'), redirect)
  assert.equal(form.get('code_verifier'), request.code_verifier)
  assert.equal(form.get('grant_type'), 'authorization_code')
})

test('incomplete or mismatched exchanges are rejected', () => {
  for (const change of [{client_id: ''}, {redirect_uri: 'https://example.org/'},
    {code: ''}, {code_verifier: 'short'}, {grant_type: 'unknown'}]) {
    assert.equal(exchange({ ...request, ...change }), null)
  }
})

test('refresh does not include the previous authorization code', () => {
  const form = exchange({ ...request, grant_type: 'refresh_token', refresh_token: 'fixture' })
  assert.equal(form.get('grant_type'), 'refresh_token')
  assert.equal(form.has('code'), false)
  assert.equal(form.has('code_verifier'), false)
  assert.equal(form.has('redirect_uri'), false)
})
