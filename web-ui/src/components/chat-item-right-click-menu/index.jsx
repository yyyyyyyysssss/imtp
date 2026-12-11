import React, { useEffect, useRef } from 'react';
import './index.less';
import { Modal, message as antdMessage } from 'antd';
import { CopyOutlined, RollbackOutlined, DeleteOutlined } from '@ant-design/icons';
import { useSelector, useDispatch } from 'react-redux';
import { deleteMessage } from '../../redux/slices/chatSlice';

const ChatItemRightClickMenu = ({ messageId, sessionId, x, y, openContentFooter, onBefore, onAfter, close }) => {
    const menuRef = useRef();
    const dispatch = useDispatch();
    const message = useSelector((state) => state.chat.entities.messages[messageId]);

    useEffect(() => {
        const handleClickOutside = (event) => {
            if (menuRef.current && !menuRef.current.contains(event.target)) {
                close();
            }
        };
        document.addEventListener('mousedown', handleClickOutside);
        return () => {
            document.removeEventListener('mousedown', handleClickOutside);
        };
    }, [close]);

    const copy = () => {
        onBefore();
        if (message?.content) {
            navigator.clipboard?.writeText(String(message.content));
            antdMessage.success('已复制');
        }
        onAfter();
    };

    const quote = () => {
        onBefore();
        openContentFooter(messageId);
        onAfter();
    };

    const del = () => {
        onBefore();
        Modal.confirm({
            title: '删除消息',
            content: '确定删除该条消息？',
            closable: true,
            centered: true,
            okText: '删除',
            okButtonProps: { danger: true },
            cancelText: '取消',
            onOk: () => {
                if (message?.id) {
                    dispatch(deleteMessage({ id: message.id, sessionId }));
                }
                onAfter(true);
            },
            onCancel: () => {
                onAfter();
            }
        });
    };

    return (
        <div
            ref={menuRef}
            className="oxygen-context-menu"
            style={{ top: y, left: x }}
        >
            <button type="button" className="oxygen-context-item" onClick={copy}>
                <CopyOutlined />
                <span>复制</span>
            </button>
            <button type="button" className="oxygen-context-item" onClick={quote}>
                <RollbackOutlined />
                <span>引用回复</span>
            </button>
            <div className="oxygen-context-divider" />
            <button type="button" className="oxygen-context-item oxygen-context-item--danger" onClick={del}>
                <DeleteOutlined />
                <span>删除消息</span>
            </button>
        </div>
    );
};

export default ChatItemRightClickMenu;
