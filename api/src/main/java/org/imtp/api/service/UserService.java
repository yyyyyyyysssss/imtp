package org.imtp.api.service;

import com.baomidou.mybatisplus.extension.service.IService;
import org.imtp.api.domain.entity.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import java.io.Serializable;

public interface UserService extends UserDetailsService, IService<User> {

    boolean saveOrUpdate(User user);

    User findByUsername(String username);

    User findByUserId(Serializable userId);

    UserDetails loadUserByUserId(Long userId) throws UsernameNotFoundException;

}
