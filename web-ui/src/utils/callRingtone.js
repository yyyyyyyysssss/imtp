// 使用 Web Audio API 轻量合成来电/去电提示音，零外部资源依赖，自动兼容浏览器静音策略

class CallRingtone {
    constructor() {
        this.ctx = null;
        this.timer = null;
        this.active = false;
    }

    start(mode = 'incoming') {
        this.stop();
        const AudioCtx = window.AudioContext || window.webkitAudioContext;
        if (!AudioCtx) {
            return;
        }
        try {
            this.ctx = new AudioCtx();
            this.active = true;
            const playPulse = () => {
                if (!this.active || !this.ctx) {
                    return;
                }
                if (this.ctx.state === 'suspended') {
                    this.ctx.resume().catch(() => {});
                }
                const now = this.ctx.currentTime;
                if (mode === 'incoming') {
                    // 柔和双音来电铃声
                    this.#tone(523.25, now, 0.22, 0.06);
                    this.#tone(659.25, now + 0.24, 0.28, 0.06);
                } else {
                    // 轻柔去电回铃音
                    this.#tone(440, now, 0.35, 0.035);
                }
            };
            playPulse();
            this.timer = setInterval(playPulse, mode === 'incoming' ? 2200 : 2800);
        } catch (err) {
            this.stop();
        }
    }

    #tone(freq, startTime, duration, volume) {
        if (!this.ctx) {
            return;
        }
        try {
            const osc = this.ctx.createOscillator();
            const gain = this.ctx.createGain();
            osc.type = 'sine';
            osc.frequency.setValueAtTime(freq, startTime);

            gain.gain.setValueAtTime(0.0001, startTime);
            gain.gain.exponentialRampToValueAtTime(volume, startTime + 0.03);
            gain.gain.exponentialRampToValueAtTime(0.0001, startTime + duration);

            osc.connect(gain);
            gain.connect(this.ctx.destination);
            osc.start(startTime);
            osc.stop(startTime + duration + 0.02);
        } catch (err) {
            // ignore audio scheduling errors
        }
    }

    stop() {
        this.active = false;
        if (this.timer) {
            clearInterval(this.timer);
            this.timer = null;
        }
        if (this.ctx) {
            try {
                this.ctx.close();
            } catch (err) {
                // ignore
            }
            this.ctx = null;
        }
    }
}

export default CallRingtone;
