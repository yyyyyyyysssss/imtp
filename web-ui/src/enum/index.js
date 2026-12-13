export const Command = Object.freeze({
    AUTHORIZATION_REQ: 120,
    AUTHORIZATION_RES: -120,
    CHAT_MESSAGE: 32,
    SIGNALING: 33,
    SYSTEM_NOTIFY: 34,
    MSG_RES: -1,
    HEARTBEAT_PING: 127,
    HEARTBEAT_PONG: -127
})

export const SignalingType = Object.freeze({
    PRE_OFFER: 1,
    OFFER: 2,
    ANSWER: 3,
    CANDIDATE: 4,
    BUSY: 5,
    CLOSE: 6
})

export const SystemNotifyType = Object.freeze({
    SESSION_READ: 1,
    SESSION_DELETE: 2
})

export const MessageType = Object.freeze({
    TEXT_MESSAGE: 1,
    VOICE_MESSAGE: 2,
    MEME_MESSAGE: 3,
    IMAGE_MESSAGE: 4,
    VIDEO_MESSAGE: 5,
    FILE_MESSAGE: 6,
    VOICE_CALL_MESSAGE: 7,
    VIDEO_CALL_MESSAGE: 8
})


export const MessageStatus = Object.freeze({
    PENDING: 'PENDING',
    SENT: 'SENT',
    DELIVERED: 'DELIVERED',
    FAILED: 'FAILED'
})

export const DeliveryMethod = Object.freeze({
    SINGLE: 'SINGLE',
    GROUP: 'GROUP'
})


export const CallOperation = Object.freeze({
    INVITE: 'INVITE',
    ACCEPT: 'ACCEPT'
})

export const CallType = Object.freeze({
    VOICE: 'VOICE',
    VIDEO: 'VIDEO'
})

export const CallStatus = Object.freeze({
    PENDING: 'PENDING',
    CONNECTING: 'CONNECTING',
    PROGRESSING: 'PROGRESSING',
    COMPLETED: 'COMPLETED',
    CANCELLED: 'CANCELLED',
    REFUSED: 'REFUSED',
    INTERRUPTED: 'INTERRUPTED'
})
