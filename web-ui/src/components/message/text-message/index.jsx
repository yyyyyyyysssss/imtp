import React from 'react';
import './index.less';
import MessageQuote from '../../message-quote';

const TextMessage = React.memo(({ content, direction, quoteMessage, onJumpToQuote }) => {
    const isRight = direction === 'RIGHT';
    return (
        <div
            className={`text-message ${isRight ? 'text-message-right' : 'text-message-left'} ${
                quoteMessage ? 'text-message-with-quote' : ''
            }`}
        >
            {quoteMessage && (
                <MessageQuote
                    message={quoteMessage}
                    variant={isRight ? 'bubble-self' : 'bubble-other'}
                    onJump={onJumpToQuote}
                />
            )}
            <div className="text-message-body">{content}</div>
        </div>
    );
});

export default TextMessage;
