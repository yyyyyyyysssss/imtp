import env from '../env';
import { Command } from '../enum';
import { getToken } from '../router/AuthProvider';

export const IMConnectionStatus = Object.freeze({
    CONNECTING: 'CONNECTING',
    OPEN: 'OPEN',
    AUTHENTICATED: 'AUTHENTICATED',
    CLOSED: 'CLOSED'
});

const INITIAL_RECONNECT_DELAY_MS = 1000;
const MAX_RECONNECT_DELAY_MS = 15000;

class IMClient {
    constructor() {
        this.ws = null;
        this.status = IMConnectionStatus.CLOSED;
        this.shouldReconnect = false;
        this.reconnectTimer = null;
        this.reconnectAttempts = 0;
        this.hasAuthenticatedOnce = false;
        this.listeners = new Map();
        this._handleOnline = this._handleOnline.bind(this);
    }

    on(event, handler) {
        if (!this.listeners.has(event)) {
            this.listeners.set(event, new Set());
        }
        const handlers = this.listeners.get(event);
        handlers.add(handler);
        return () => {
            handlers.delete(handler);
        };
    }

    emit(event, payload) {
        const handlers = this.listeners.get(event);
        if (!handlers || handlers.size === 0) {
            return;
        }
        handlers.forEach((handler) => {
            try {
                handler(payload);
            } catch (err) {
                console.error(`[IMClient] listener error on "${event}":`, err);
            }
        });
    }

    getSocket() {
        return this.ws;
    }

    getStatus() {
        return this.status;
    }

    isConnected() {
        return this.ws !== null && this.ws.readyState === WebSocket.OPEN;
    }

    _setStatus(nextStatus) {
        if (this.status !== nextStatus) {
            this.status = nextStatus;
            this.emit('status', nextStatus);
        }
    }

    _clearReconnectTimer() {
        if (this.reconnectTimer) {
            clearTimeout(this.reconnectTimer);
            this.reconnectTimer = null;
        }
    }

    _handleOnline() {
        if (this.shouldReconnect && !this.isConnected()) {
            this._clearReconnectTimer();
            this.reconnectAttempts = 0;
            this._openSocket();
        }
    }

    connect() {
        this.shouldReconnect = true;
        if (typeof window !== 'undefined') {
            window.removeEventListener('online', this._handleOnline);
            window.addEventListener('online', this._handleOnline);
        }
        if (
            this.ws &&
            (this.ws.readyState === WebSocket.OPEN || this.ws.readyState === WebSocket.CONNECTING)
        ) {
            return;
        }
        this._openSocket();
    }

    disconnect() {
        this.shouldReconnect = false;
        this._clearReconnectTimer();
        if (typeof window !== 'undefined') {
            window.removeEventListener('online', this._handleOnline);
        }
        if (this.ws) {
            const oldWs = this.ws;
            this.ws = null;
            oldWs.onopen = null;
            oldWs.onmessage = null;
            oldWs.onerror = null;
            oldWs.onclose = null;
            try {
                oldWs.close();
            } catch (err) {
                // ignore close errors on already-closed socket
            }
        }
        this.reconnectAttempts = 0;
        this.hasAuthenticatedOnce = false;
        this._setStatus(IMConnectionStatus.CLOSED);
    }

    _openSocket() {
        this._clearReconnectTimer();
        if (this.ws) {
            const oldWs = this.ws;
            this.ws = null;
            oldWs.onopen = null;
            oldWs.onmessage = null;
            oldWs.onerror = null;
            oldWs.onclose = null;
            try {
                oldWs.close();
            } catch (err) {
                // ignore
            }
        }

        const ws = new WebSocket(env.wobsocketUrl);
        this.ws = ws;
        this._setStatus(IMConnectionStatus.CONNECTING);

        ws.onopen = () => {
            if (this.ws !== ws) {
                return;
            }
            this._setStatus(IMConnectionStatus.OPEN);
            const token = getToken();
            if (token) {
                ws.send(token);
            }
        };

        ws.onmessage = (event) => {
            if (this.ws !== ws) {
                return;
            }
            let packet;
            try {
                packet = JSON.parse(event.data);
            } catch (err) {
                console.error('[IMClient] failed to parse WS message:', err);
                return;
            }
            const header = packet?.header;
            if (!header) {
                return;
            }
            const { cmd } = header;

            if (cmd === Command.HEARTBEAT_PING) {
                this.sendRaw({
                    cmd: Command.HEARTBEAT_PONG,
                    sender: 0,
                    receiver: 0
                });
                return;
            }
            if (cmd === Command.HEARTBEAT_PONG) {
                return;
            }
            if (cmd === Command.AUTHORIZATION_RES) {
                if (packet.authenticated) {
                    const isReconnect = this.hasAuthenticatedOnce;
                    this.hasAuthenticatedOnce = true;
                    this.reconnectAttempts = 0;
                    this._setStatus(IMConnectionStatus.AUTHENTICATED);
                    this.emit('authenticated', { isReconnect });
                    if (isReconnect) {
                        this.emit('reconnected');
                    }
                } else {
                    console.warn('[IMClient] websocket authentication failed');
                    this.emit('auth_failed', packet);
                }
                return;
            }

            this.emit('message', packet);

            switch (cmd) {
                case Command.MSG_RES:
                    this.emit('ack', packet);
                    break;
                case Command.CHAT_MESSAGE:
                    this.emit('chat', packet);
                    break;
                case Command.SIGNALING:
                    this.emit('signaling', packet);
                    break;
                case Command.SYSTEM_NOTIFY:
                    this.emit('notify', packet);
                    break;
                default:
                    break;
            }
        };

        ws.onerror = (error) => {
            if (this.ws !== ws) {
                return;
            }
            console.error('[IMClient] websocket error:', error);
        };

        ws.onclose = () => {
            if (this.ws !== ws) {
                return;
            }
            this.ws = null;
            this._setStatus(IMConnectionStatus.CLOSED);
            if (this.shouldReconnect) {
                this._scheduleReconnect();
            }
        };
    }

    _scheduleReconnect() {
        this._clearReconnectTimer();
        const delay = Math.min(
            INITIAL_RECONNECT_DELAY_MS * Math.pow(2, this.reconnectAttempts),
            MAX_RECONNECT_DELAY_MS
        );
        this.reconnectAttempts += 1;
        this.reconnectTimer = setTimeout(() => {
            if (this.shouldReconnect) {
                this._openSocket();
            }
        }, delay);
    }

    sendRaw(payload) {
        if (!this.isConnected()) {
            return false;
        }
        try {
            const data = typeof payload === 'string' ? payload : JSON.stringify(payload);
            this.ws.send(data);
            return true;
        } catch (err) {
            console.error('[IMClient] sendRaw failed:', err);
            return false;
        }
    }

    sendChatMessage(msg) {
        if (!msg) {
            return false;
        }
        return this.sendRaw({
            cmd: Command.CHAT_MESSAGE,
            ackId: msg.ackId,
            msgType: msg.type,
            sender: msg.sender,
            receiver: msg.receiver,
            deliveryMethod: msg.deliveryMethod,
            content: msg.content,
            contentMetadata: msg.contentMetadata
        });
    }

    sendPacket(msg) {
        if (!msg) {
            return false;
        }
        if (msg.cmd !== undefined) {
            return this.sendRaw(msg);
        }
        return this.sendChatMessage(msg);
    }
}

export const imClient = new IMClient();
export default imClient;
