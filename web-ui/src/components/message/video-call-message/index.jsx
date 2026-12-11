import React from 'react';
import { CallType } from '../../../enum';
import CallMessageBubble, { getCallStatusMeta } from '../call-message-bubble';
import { VideoMessageIcon } from '../../customIcon';

const VideoCallMessage = React.memo(({ callStatus, self, durationDesc, onRedial }) => {
    return (
        <CallMessageBubble
            callType={CallType.VIDEO}
            callStatus={callStatus}
            self={self}
            durationDesc={durationDesc}
            onRedial={onRedial}
        />
    );
});

export const SubVideoCallMessage = ({ callStatus, self, durationDesc, color = 'currentColor' }) => {
    const meta = getCallStatusMeta(callStatus, self, durationDesc, CallType.VIDEO);
    return (
        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6, color }}>
            <VideoMessageIcon size={18} color={color} />
            <span style={{ whiteSpace: 'nowrap' }}>{meta.title}</span>
        </span>
    );
};

export default VideoCallMessage;
