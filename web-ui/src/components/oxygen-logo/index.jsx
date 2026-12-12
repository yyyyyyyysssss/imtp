import React from 'react';
import oxygenLogoSvg from '../../logo.svg';

/**
 * Oxygen 品牌 Logo 组件：直接引用静态矢量资产 src/logo.svg（与桌面端 oxygen_logo.svg / png / ico 同源）
 */
const OxygenLogo = ({ size = 64, shadow = true, className = '', style = {} }) => {
    return (
        <img
            src={oxygenLogoSvg}
            width={size}
            height={size}
            alt="Oxygen IM"
            draggable={false}
            className={className}
            style={{
                display: 'inline-block',
                width: `${size}px`,
                height: `${size}px`,
                flexShrink: 0,
                userSelect: 'none',
                filter: shadow ? 'drop-shadow(0 8px 18px rgba(20, 150, 235, 0.26))' : undefined,
                ...style
            }}
        />
    );
};

export default OxygenLogo;
