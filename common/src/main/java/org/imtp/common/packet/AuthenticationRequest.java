package org.imtp.common.packet;

import io.netty.buffer.ByteBuf;
import io.netty.util.internal.StringUtil;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.base.Header;

/**
 * 鉴权请求（Command.AUTHORIZATION_REQ = 120）
 */
public class AuthenticationRequest extends AbstractSystemMessage {

    private String token;

    public AuthenticationRequest() {
        super();
    }

    public AuthenticationRequest(String token) {
        super(0, 0, Command.AUTHORIZATION_REQ);
        if (token == null || token.isEmpty()) {
            throw new IllegalArgumentException("token must not be null or empty");
        }
        this.text = token;
        this.token = token;
    }

    public AuthenticationRequest(ByteBuf byteBuf, Header header) {
        super(byteBuf, header);
        if (!StringUtil.isNullOrEmpty(this.text)) {
            this.token = this.text;
        }
    }

    @Override
    protected void encodeTail(ByteBuf byteBuf) {
    }

    @Override
    protected int getTailLength() {
        return 0;
    }

    public String getToken() {
        return token;
    }
}
