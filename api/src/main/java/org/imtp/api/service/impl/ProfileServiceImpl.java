package org.imtp.api.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.api.config.exception.BusinessException;
import org.imtp.api.domain.dto.ChangePasswordDTO;
import org.imtp.api.domain.entity.User;
import org.imtp.api.domain.vo.UserInfoVO;
import org.imtp.api.service.ProfileService;
import org.imtp.api.service.UserService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * @Description
 * @Author ys
 * @Date 2025/6/10 9:10
 */
@Service
@Slf4j
public class ProfileServiceImpl implements ProfileService {

    @Resource
    private UserService userService;

    @Resource
    private PasswordEncoder passwordEncoder;

    @Override
    public UserInfoVO userInfo(Long userId) {
        User user = userService.findByUserId(userId);
        if (user == null) {
            throw new BusinessException("用户不存在");
        }
        UserInfoVO userInfoVO = new UserInfoVO();
        userInfoVO.setId(user.getId());
        userInfoVO.setUsername(user.getUsername());
        userInfoVO.setNickname(user.getNickname());
        userInfoVO.setAvatar(user.getAvatar());
        return userInfoVO;
    }

    @Override
    public Boolean changePassword(Long userId, ChangePasswordDTO changePasswordDTO) {
        QueryWrapper<User> userQueryWrapper = new QueryWrapper<>();
        userQueryWrapper
                .lambda()
                .select(User::getId, User::getPassword)
                .eq(User::getId, userId);
        User user = userService.getOne(userQueryWrapper);
        if (user == null){
            throw new BusinessException("用户不存在");
        }
        if (!passwordEncoder.matches(changePasswordDTO.getOriginPassword(), user.getPassword())){
            throw new BusinessException("原密码不正确");
        }
        if(passwordEncoder.matches(changePasswordDTO.getNewPassword(), user.getPassword())){
            throw new BusinessException("新密码不能与原密码相同");
        }
        String newEncodedPassword = passwordEncoder.encode(changePasswordDTO.getNewPassword());
        UpdateWrapper<User> userUpdateWrapper = new UpdateWrapper<>();
        userUpdateWrapper
                .lambda()
                .set(User::getPassword, newEncodedPassword)
                .eq(User::getId, userId);
        return userService.update(userUpdateWrapper);
    }

    @Override
    public Boolean changeAvatar(Long userId, String avatarUrl) {
        QueryWrapper<User> userQueryWrapper = new QueryWrapper<>();
        userQueryWrapper
                .lambda()
                .select(User::getId)
                .eq(User::getId, userId);
        User user = userService.getOne(userQueryWrapper);
        if (user == null){
            throw new BusinessException("用户不存在");
        }
        UpdateWrapper<User> userUpdateWrapper = new UpdateWrapper<>();
        userUpdateWrapper
                .lambda()
                .set(User::getAvatar, avatarUrl)
                .eq(User::getId, userId);
        return userService.update(userUpdateWrapper);
    }
}
