// 全局环境变量
const env = {
    apiUrl: 'http://127.0.0.1:9090',
    wobsocketUrl: 'ws://127.0.0.1:8080/im',
    iceServers: [
        {
            urls: 'stun:ys0921.top:25349'
        },
        {
            urls: 'turn:ys0921.top:23478',
            username: 'ys',
            credential: 'Yan@136156'
        }
    ]
};

export default env;
