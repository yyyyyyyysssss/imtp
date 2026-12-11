import React from 'react';
import { useSelector } from 'react-redux';
import { CloseOutlined } from '@ant-design/icons';
import './index.less';
import MessageQuote from '../message-quote';

const ChatItemContentFooter = React.memo(({ messageId, closeContentFooter }) => {
    const message = useSelector((state) => state.chat.entities.messages[messageId]);

    if (!message) {
        return null;
    }

    return (
        <div className="oxygen-quote-preview-inner">
            <MessageQuote message={message} variant="composer" />
            <button
                type="button"
                className="oxygen-quote-close-btn"
                onClick={closeContentFooter}
                aria-label="取消引用"
            >
                <CloseOutlined />
            </button>
        </div>
    );
});

export default ChatItemContentFooter;
