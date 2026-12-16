// 全局环境变量
const env = {
    apiUrl: 'http://localhost:9090',
    wobsocketUrl: 'ws://localhost:8080/im',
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
