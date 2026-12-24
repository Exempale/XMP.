// Bind to loopback behind an HTTPS reverse proxy with rate and request size limits.
import { createServer } from 'node:http'
import { pathToFileURL } from 'node:url'

const redirect = 'io.exempale.xmp://oauth/soundcloud'

export function exchangeForm(input, id, secret) {
  const grant = input.get('grant_type')
  if (!id || !secret || input.get('client_id') !== id) return null
  const form = new URLSearchParams({ client_id: id, client_secret: secret, grant_type: grant })
  if (grant === 'authorization_code' && input.get('redirect_uri') === redirect &&
      input.get('code') && /^[a-zA-Z0-9._~-]{43,128}$/.test(input.get('code_verifier') || '')) {
    form.set('redirect_uri', redirect)
    form.set('code', input.get('code'))
    form.set('code_verifier', input.get('code_verifier'))
  } else if (grant === 'refresh_token' && input.get('refresh_token')) {
    form.set('refresh_token', input.get('refresh_token'))
  } else return null
  return form
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const { SOUNDCLOUD_CLIENT_ID: id, SOUNDCLOUD_CLIENT_SECRET: secret } = process.env
  if (!id || !secret) throw Error('Missing SoundCloud application configuration')
  createServer(async (req, res) => {
    res.setHeader('content-type', 'application/json')
    res.setHeader('cache-control', 'no-store')
    const fail = status => res.writeHead(status).end('{"error":"invalid_request"}')
    if (req.url !== '/soundcloud/token' || req.method !== 'POST' ||
        !req.headers['content-type']?.startsWith('application/x-www-form-urlencoded')) return fail(400)
    try {
      let raw = ''
      for await (const chunk of req) {
        raw += chunk
        if (raw.length > 16384) return fail(413)
      }
      const body = exchangeForm(new URLSearchParams(raw), id, secret)
      if (!body) return fail(400)
      const upstream = await fetch('https://secure.soundcloud.com/oauth/token', {
        method: 'POST', redirect: 'error', body, signal: AbortSignal.timeout(12000)
      })
      if (!upstream.ok) return fail(upstream.status)
      const { access_token, refresh_token, expires_in, token_type } = await upstream.json()
      res.end(JSON.stringify({ access_token, refresh_token, expires_in, token_type: token_type || 'OAuth' }))
    } catch { fail(502) }
  }).listen(8080, '127.0.0.1')
}
