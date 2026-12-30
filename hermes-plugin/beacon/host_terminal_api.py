"""The phone's owner-bound host-terminal ticket and private-gateway relay."""
import asyncio
import contextlib
import ipaddress
import json
import logging
import re
import sys
import time
from collections.abc import Callable
from dataclasses import dataclass
from urllib.parse import urlencode, urlsplit

from fastapi import APIRouter, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse

SUBPROTOCOL = 'beacon-host-terminal-v1'
SOCKET_PATH = '/api/plugins/beacon/host-terminal/ws'
TICKET_SECONDS = 30
HOLD_SECONDS = 7 * 24 * 60 * 60
CHECK_SECONDS = 30.0  # how often an open terminal asks whether its phone is still linked
# The upstream dial takes frames up to Hermes' own Webapp socket limit, hermes_cli.web_server_boundary._DESKTOP_ATTACHMENT_WS_MAX_BYTES
# (384 MiB, served as uvicorn ws_max_size in hermes_cli/web_server.py): a frame Hermes' own socket accepts is never refused here,
# and the relay never buffers a larger frame than Hermes itself would.
MAX_FRAME = 384 * 1024 * 1024
NO_STORE = {'Cache-Control': 'no-store'}
ATTACH = re.compile(r'[A-Za-z0-9_-]{43}')
TICKET = re.compile(r'[A-Za-z0-9_-]{20,256}')
UNSUPPORTED = 'Webapp host-terminal tickets are unavailable on this surface'
QUIET_LOGGER = logging.Logger('beacon.host-terminal.websocket', logging.CRITICAL)
QUIET_LOGGER.addHandler(logging.NullHandler())
log = logging.getLogger('beacon.host-terminal.api')


class _ProfileRevoked(LookupError):
    pass


@dataclass
class _Opening:
    mint_close: Callable | None
    terminal_id: str | None = None


def _terminal_meta(data):
    from hermes_cli.web_host_terminal import META_PREFIX
    if isinstance(data, str) and len(data) <= 4096 and data.startswith(META_PREFIX):
        try:
            meta = json.loads(data[len(META_PREFIX):])
        except (ValueError, RecursionError):
            return {}
        if isinstance(meta, dict):
            return meta
    return {}


def _new_terminal_id(data):
    meta = _terminal_meta(data)
    token = meta.get('terminalId')
    if meta.get('reconnected') is False and isinstance(token, str) and ATTACH.fullmatch(token):
        return token
    return None


def private_name(host):
    """471: a shell on this PC is given out only under a private name: the tailnet (Funnel is refused by tailnet_only),
    this PC, a local network name or a private address. A public proxy that hides its own name is the app's to refuse."""
    name = (host or '').strip().casefold()
    name = (name[1:].partition(']')[0] if name.startswith('[') else name.partition(':')[0]).rstrip('.')
    try:
        return not ipaddress.ip_address(name).is_global
    except ValueError:
        return bool(name) and ('.' not in name or name.endswith(('.ts.net', '.local', '.localdomain')))


def options(value):
    if not isinstance(value, dict) or set(value) - {'cols', 'rows', 'attach', 'action'}:
        raise HTTPException(400, 'Invalid host-terminal ticket request')
    cols, rows = value.get('cols', 80), value.get('rows', 24)
    if type(cols) is not int or not 2 <= cols <= 2000 or type(rows) is not int or not 2 <= rows <= 1000:
        raise HTTPException(400, 'Invalid host-terminal dimensions')
    attach = value.get('attach')
    if 'attach' in value and (not isinstance(attach, str) or not ATTACH.fullmatch(attach)):
        raise HTTPException(400, 'Invalid host-terminal attach')
    action = value.get('action')
    if 'action' in value and (action != 'close' or attach is None):
        raise HTTPException(400, 'Invalid host-terminal action')
    result = {'cols': cols, 'rows': rows}
    if attach is not None:
        result['attach'] = attach
    if action is not None:
        result['action'] = action
    return result


def _upstream_url(ws_origin, ticket, binding):
    query = [('ticket', ticket), ('cols', binding['cols']), ('rows', binding['rows']),
             ('profile', binding['profile'])]
    for name in ('attach', 'action'):
        if name in binding:
            query.append((name, binding[name]))
    return ws_origin + '/api/host-terminal?' + urlencode(query)


def _sendable(code):
    if type(code) is not int:
        return 1011
    if 1000 <= code <= 1003 or 1007 <= code <= 1014 or 3000 <= code <= 4999:
        return code
    return 1011


async def _close_phone(socket, code, reason):
    with contextlib.suppress(Exception):
        await socket.close(code=code, reason=reason)


async def _relay(phone, upstream, settle, still_linked, opening=None):
    from websockets.exceptions import ConnectionClosed

    disconnected = False

    async def removed():
        while True:
            await asyncio.sleep(CHECK_SECONDS)
            try:
                await asyncio.to_thread(still_linked)
            except _ProfileRevoked:
                return 'relay', 4403, ''
            except LookupError:
                return 'relay', 4401, ''  # this phone is no longer the owner's: the page offers a sign-in, not another try
            except Exception as error:  # a check that failed is not a refusal: the shell stays, the next one asks again
                log.info('host terminal device check failed (%s)', type(error).__name__)

    async def outgoing():
        nonlocal disconnected
        while True:
            try:
                message = await phone.receive()
            except (WebSocketDisconnect, OSError, RuntimeError):
                disconnected = True
                return 'phone', 1006, ''
            if message['type'] == 'websocket.disconnect':
                disconnected = True
                return 'phone', message.get('code') or 1000, message.get('reason') or ''
            data = message.get('bytes')
            if data is None:
                data = message.get('text')
            if data is None:
                continue
            try:
                await upstream.send(data)
            except ConnectionClosed:
                return 'upstream', upstream.close_code or 1006, upstream.close_reason or ''

    async def incoming():
        with contextlib.suppress(ConnectionClosed):
            async for data in upstream:
                if phone is None:
                    continue
                try:
                    if isinstance(data, bytes):
                        await phone.send_bytes(data)
                    else:
                        if opening is not None and opening.mint_close is not None:
                            opening.terminal_id = _new_terminal_id(data)
                        await phone.send_text(data)
                        if not disconnected and opening is not None and opening.terminal_id is not None:
                            opening.mint_close = None
                except (WebSocketDisconnect, OSError, RuntimeError):
                    return 'phone', 1006, ''
        return 'upstream', upstream.close_code or 1006, upstream.close_reason or ''

    tasks = [asyncio.create_task(incoming()), asyncio.create_task(removed())]
    if phone is not None:
        tasks.append(asyncio.create_task(outgoing()))
    side, code, reason = 'relay', 1011, ''
    try:
        done, _ = await asyncio.wait(tasks, timeout=HOLD_SECONDS if phone is None else None,
                                     return_when=asyncio.FIRST_COMPLETED)
        if phone is None:
            return
        side, code, reason = next(task for task in tasks if task in done).result()
    except Exception:
        side, code, reason = 'relay', 1011, ''
    finally:
        for task in tasks:
            if not task.done():
                task.cancel()
        await settle(asyncio.gather(*tasks, return_exceptions=True))

    if side == 'phone':
        return True
    if side == 'upstream':
        sendable = _sendable(code)
        if code in (1005, 1006) or sendable == 1011 and code != 1011:
            code, reason = 1011, ''
        else:
            code = sendable
    await _close_phone(phone, code, reason)
    return False


def build_router(mobile, dashboard_identity, enforce, profile_names, check_device, body):
    ct = sys.modules['beacon_canonical_transport']
    cache = ct.TicketCache(capacity=16, ttl=TICKET_SECONDS)
    holds = {}

    @contextlib.asynccontextmanager
    async def lifespan(app):
        try:
            yield
        finally:
            active = [task for task in holds if task.get_loop() is asyncio.get_running_loop()]
            await ct.settle(asyncio.gather(*(holds[task].close() for task in active), return_exceptions=True))
            await ct.settle(asyncio.gather(*active, return_exceptions=True))

    router = APIRouter(lifespan=lifespan)

    async def hold(upstream, still_linked):
        # Hermes records output before forwarding it. Keep reading until the next attach takes over.
        try:
            await _relay(None, upstream, ct.settle, still_linked)
        finally:
            with contextlib.suppress(Exception):
                await ct.settle(upstream.close())

    @router.post('/mobile/host-terminal/ticket')
    async def ticket(request: Request):
        def authorize():
            owner, provider, profile = ct.authorize_request(request, mobile, dashboard_identity, enforce,
                                                            profile_names, check_device)
            if not private_name(request.headers.get('host')):
                raise HTTPException(403, 'Use Tailscale or your home network.')
            device = request.headers.get('x-beacon-device-id')
            try:
                mobile.touch_device(owner, provider, profile, device, True, True)
            except LookupError:
                raise HTTPException(403, 'Device required') from None
            expires = getattr(request.state.session, 'expires_at', None)
            if type(expires) is not int or expires <= time.time():
                raise HTTPException(401, 'Verified native session required')
            return owner, provider, profile, device, expires

        owner, provider, profile, device, session_expires = await asyncio.to_thread(authorize)
        value = options(await body(request, 1024))
        expires = min(session_expires, time.time() + TICKET_SECONDS)
        try:
            issued = cache.issue(None, loop=asyncio.get_running_loop())
        except ValueError:
            raise HTTPException(503, 'Host terminal busy') from None
        access_token = getattr(request.state.session, 'access_token', None)
        try:
            home = await asyncio.to_thread(ct.native_policy, profile)
            endpoint = await asyncio.to_thread(ct.discover, home)
            timeout = min(5.0, expires - time.time())
            status, detail, upstream_ticket = await asyncio.to_thread(
                ct.host_terminal_ticket, endpoint, access_token, timeout)
            if status == 404 and detail == UNSUPPORTED:
                raise HTTPException(404, UNSUPPORTED)
            if status == 401:
                enabled = False
                try:
                    enabled = await asyncio.to_thread(ct.web_access_on, home)
                except Exception:
                    pass
                raise HTTPException(401, ct.WEB_ACCESS_ON if enabled else 'Verified native session required')
            if status == 403:
                raise HTTPException(403, 'Host terminal unavailable')
            if status != 200 or not isinstance(upstream_ticket, str) or not TICKET.fullmatch(upstream_ticket):
                raise ValueError('Host terminal unavailable')
            origin = urlsplit(endpoint.api_origin)
            ws_origin = ('wss' if origin.scheme == 'https' else 'ws') + '://' + origin.netloc
            binding = {'owner': owner, 'provider': provider, 'profile': profile, 'device': device,
                       'expires': expires, 'ws_origin': ws_origin, 'upstream_ticket': upstream_ticket, **value}
            if 'attach' not in binding:
                def mint_close():
                    timeout = min(5.0, session_expires - time.time())
                    return ct.host_terminal_ticket(endpoint, access_token, timeout) if timeout > 0 else (401, '', None)
                binding['mint_close'] = mint_close
            if not cache.replace(issued, binding):
                raise HTTPException(401, 'Verified native session required')
            expires_in = min(cache.remaining(issued), int(binding['expires'] - time.time()))
            if expires_in < 1:
                raise HTTPException(401, 'Verified native session required')
        except HTTPException:
            cache.consume(issued)
            raise
        except Exception as error:
            cache.consume(issued)
            if str(error) == 'Verified native session required':
                raise HTTPException(401, 'Verified native session required') from None
            log.info('host terminal ticket failed (%s)', type(error).__name__)
            raise HTTPException(503, 'Host terminal unavailable') from None
        return JSONResponse({'ticket': issued, 'hermes_ticket': ct.hermes_ticket(request), 'path': SOCKET_PATH,
                             'subprotocol': SUBPROTOCOL, 'expires_in': expires_in, 'profile': profile}, headers=NO_STORE)

    async def dial(binding):
        url = _upstream_url(binding['ws_origin'], binding['upstream_ticket'], binding)
        return await ct.no_redirect_connect(url, proxy=None, compression=None, open_timeout=5, close_timeout=2,
                                            max_size=MAX_FRAME, max_queue=1, logger=QUIET_LOGGER)

    async def close_unannounced(upstream, binding, opening):
        from websockets.exceptions import ConnectionClosed
        try:
            token = opening.terminal_id or _new_terminal_id(await asyncio.wait_for(upstream.recv(), timeout=5))
        except (ConnectionClosed, TimeoutError):
            return
        if token is None:
            return
        try:
            # Disconnecting only detaches the PTY. A fresh one-use ticket carries Hermes' actual close action.
            status, _, ticket = await asyncio.to_thread(opening.mint_close)
            if status != 200 or not isinstance(ticket, str) or not TICKET.fullmatch(ticket):
                raise RuntimeError('Host terminal close ticket unavailable')
            closing = await dial({**binding, 'upstream_ticket': ticket, 'attach': token, 'action': 'close'})
            try:
                receipt = _terminal_meta(await asyncio.wait_for(closing.recv(), timeout=5))
                if receipt.get('terminalId') != token or receipt.get('closed') is not True:
                    raise RuntimeError('Host terminal close not confirmed')
            finally:
                await closing.close()
        except Exception as error:
            log.info('Unannounced host terminal close failed (%s)', type(error).__name__)

    @router.websocket('/host-terminal/ws')
    async def host_terminal(socket: WebSocket):
        from hermes_cli.web_server_boundary import ws_client_reason, ws_host_origin_reason
        offered = [part.strip() for value in socket.headers.getlist('sec-websocket-protocol')
                   for part in value.split(',') if part.strip()]
        tickets = [value[len('beacon-ticket.'):] for value in offered if value.startswith('beacon-ticket.')]
        if (offered.count(SUBPROTOCOL) != 1 or len(tickets) != 1 or len(offered) != 2
                or not TICKET.fullmatch(tickets[0]) or set(socket.query_params) - {'ticket'}
                or not private_name(socket.headers.get('host'))
                or ws_client_reason(socket, socket.app.state) is not None
                or ws_host_origin_reason(socket, socket.app.state) is not None):
            await socket.close(code=1008)
            return
        binding = cache.consume(tickets[0])
        if binding is None:
            await socket.close(code=1008)
            return

        def still_linked():
            """Check the current owner, phone and explicit profile grants on each relay pass."""
            owner, provider = binding['owner'], binding['provider']
            cfg = mobile.settings()
            if (cfg.get('owner_id', owner), cfg.get('owner_provider', provider)) != (owner, provider):
                raise LookupError('owner_changed')
            profiles = cfg.get('profiles')
            if isinstance(profiles, list) and all(isinstance(p, str) and p.strip() for p in profiles):
                if binding['profile'] not in profiles:
                    raise _ProfileRevoked('profile_removed')
            mobile.touch_device(owner, provider, binding['profile'], binding['device'], False, True)

        def revalidate():
            ct.revalidate_binding(socket, binding, mobile, profile_names, check_device)
            still_linked()

        try:
            await asyncio.to_thread(revalidate)
        except Exception:
            await socket.close(code=1008)
            return
        await socket.accept(subprotocol=SUBPROTOCOL)
        opening = _Opening(binding.pop('mint_close', None))
        upstream = None
        try:
            upstream = await dial(binding)
            detached = await _relay(socket, upstream, ct.settle, still_linked, opening)
            if detached and 'action' not in binding and opening.mint_close is None:
                task = asyncio.create_task(hold(upstream, still_linked))
                holds[task] = upstream
                task.add_done_callback(holds.pop)
                upstream = None
        except asyncio.CancelledError:
            await _close_phone(socket, 1001, '')
            raise
        except Exception as error:
            log.info('host terminal relay failed (%s)', type(error).__name__)
            await _close_phone(socket, 1011, '')
        finally:
            if upstream is not None:
                try:
                    if opening.mint_close is not None:
                        await ct.settle(close_unannounced(upstream, binding, opening))
                finally:
                    with contextlib.suppress(Exception):
                        await ct.settle(upstream.close())

    return router
