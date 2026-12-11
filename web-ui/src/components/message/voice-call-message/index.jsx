import React from 'react';
import { CallType } from '../../../enum';
import CallMessageBubble, { getCallStatusMeta } from '../call-message-bubble';
import { VoiceCallOutlined } from '../../customIcon';

const VoiceCallMessage = React.memo(({ callStatus, self, durationDesc, onRedial }) => {
    return (
        <CallMessageBubble
            callType={CallType.VOICE}
            callStatus={callStatus}
            self={self}
            durationDesc={durationDesc}
            onRedial={onRedial}
        />
    );
});

export const SubVoiceCallMessage = ({ callStatus, self, durationDesc, color = 'currentColor' }) => {
    const meta = getCallStatusMeta(callStatus, self, durationDesc, CallType.VOICE);
    return (
        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6, color }}>
            <VoiceCallOutlined size={18} color={color} />
            <span style={{ whiteSpace: 'nowrap' }}>{meta.title}</span>
        </span>
    );
};

export default VoiceCallMessage;
