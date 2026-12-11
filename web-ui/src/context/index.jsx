import { createContext, useState, useEffect, useContext, useMemo } from 'react';
import imClient, { IMConnectionStatus } from '../services/imClient';

export const HomeContext = createContext();

export const ChatPanelContext = createContext();

export const FriendPanelContext = createContext();

export const GroupPanelContext = createContext();

// websocket
const WebSocketContext = createContext();

export const WebSocketProvider = ({ children }) => {
    const [status, setStatus] = useState(() => imClient.getStatus());

    useEffect(() => {
        const unsubscribe = imClient.on('status', (nextStatus) => {
            setStatus(nextStatus);
        });
        imClient.connect();
        return () => {
            unsubscribe();
            imClient.disconnect();
        };
    }, []);

    const value = useMemo(
        () => ({
            imClient,
            status,
            connected:
                status === IMConnectionStatus.AUTHENTICATED ||
                status === IMConnectionStatus.OPEN,
            socket: imClient.getSocket()
        }),
        [status]
    );

    return (
        <WebSocketContext.Provider value={value}>
            {children}
        </WebSocketContext.Provider>
    );
};

export const useWebSocket = () => {
    const context = useContext(WebSocketContext);
    if (context === undefined) {
        throw new Error('useWebSocket must be used within a WebSocketProvider');
    }
    return context;
};
