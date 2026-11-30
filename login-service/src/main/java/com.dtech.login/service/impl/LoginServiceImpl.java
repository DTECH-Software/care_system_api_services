/**
 * User: Himal_J
 * Date: 2/4/2025
 * Time: 9:31 AM
 * <p>
 */

package com.dtech.login.service.impl;

import com.dtech.login.dto.request.ChannelRequestDTO;
import com.dtech.login.dto.request.LoginRequestDTO;
import com.dtech.login.dto.request.ChannelMbDeviceDetailsDTO;
import com.dtech.login.dto.response.AccessTokenResponseDTO;
import com.dtech.login.dto.response.ApiResponse;
import com.dtech.login.dto.response.ApplicationUserDetailsResponseDTO;
import com.dtech.login.enums.Channel;
import com.dtech.login.enums.Messages;
import com.dtech.login.enums.Status;
import com.dtech.login.feign.AuthFeignClient;
import com.dtech.login.feign.TokenFeignClient;
import com.dtech.login.mapper.CommonRequestMapper;
import com.dtech.login.model.ApplicationPasswordPolicy;
import com.dtech.login.model.ApplicationUser;
import com.dtech.login.model.ApplicationUserDeviceDetails;
import com.dtech.login.model.ApplicationUserSession;
import com.dtech.login.model.WebUser;
import com.dtech.login.repository.ApplicationPasswordPolicyRepository;
import com.dtech.login.repository.ApplicationUserDeviceDetailsRepository;
import com.dtech.login.repository.ApplicationUserRepository;
import com.dtech.login.repository.ApplicationUserSessionRepository;
import com.dtech.login.repository.WebUserRepository;
import com.dtech.login.service.LoginService;
import com.dtech.login.util.*;
import com.google.gson.Gson;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;

import org.modelmapper.ModelMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.NoSuchAlgorithmException;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;


@Service
@RequiredArgsConstructor
@Log4j2
public class LoginServiceImpl implements LoginService {
    private static final String WEB_TOKEN_USERNAME_PREFIX = "WEB:";
    private static final String DUMMY_MOBILE_PREFIX = "0000";
    private static final List<String> ASSISTED_LOGIN_ROLES = List.of(
            "HRADMIN", "HR_ADMIN", "HR", "SUPERADMIN", "DEVTEST");

    @Autowired
    private final ApplicationUserRepository applicationUserRepository;

    @Autowired
    private final ResponseUtil responseUtil;

    @Autowired
    private final ApplicationUserSessionRepository applicationUserSessionRepository;

    @Autowired
    private final Gson gson;

    @Autowired
    private final MessageSource messageSource;

    @Autowired
    private final ApplicationPasswordPolicyRepository applicationPasswordPolicyRepository;

    @Autowired
    private final TokenFeignClient tokenFeignClient;

    @Autowired
    private final ApplicationUserDeviceDetailsRepository applicationUserDeviceDetailsRepository;

    @Autowired
    private final AuthFeignClient authFeignClient;

    @Autowired
    private final ModelMapper modelMapper;

    @Autowired
    private final WebUserRepository webUserRepository;

    @Override
    @Transactional
    public ResponseEntity<ApiResponse<Object>> logIn(LoginRequestDTO loginRequestDTO, Locale locale) {

        try {
            log.info("Processing login request username:-{} password:-{} ", loginRequestDTO.getUsername(), loginRequestDTO.getPassword());
            String username = loginRequestDTO.getUsername().trim();
            String password = loginRequestDTO.getPassword().trim();

            Optional<ApplicationUser> optionalUser = applicationUserRepository.findByUsernameAndUserPersonalDetails_UserStatus(username, Status.ACTIVE);

            if (optionalUser.isEmpty()) {
                log.info("Login request find by email {} ", username);
                optionalUser = applicationUserRepository.findByPrimaryEmailIgnoreCaseAndUserPersonalDetails_UserStatus(username,Status.ACTIVE);
                loginRequestDTO.setUsername(optionalUser.isEmpty() ? "" : optionalUser.get().getUsername());
            }
            if (optionalUser.isEmpty()) {
                return loginWebUser(loginRequestDTO, username, password, locale);
            }
            return optionalUser.map(user -> {

                String hashPasswordRequest = "";
                try {
                    hashPasswordRequest = PasswordUtil.passwordEncoder(user.getUserKey(), password);
                } catch (NoSuchAlgorithmException e) {
                    throw new RuntimeException(e);
                }
                log.info("password decoder:-{}", hashPasswordRequest);
                if (user.getPassword().equals(hashPasswordRequest)) {

                    if(user.isReset() || user.getLoginStatus() == Status.INACTIVE) {
                        log.info("user is reset state or inactive {}",user.getUsername());
                        return ResponseEntity.ok().body(responseUtil.error(null, 1004, messageSource.getMessage(ResponseMessageUtil.LOGIN_STATUS_INACTIVE_OR_EXPECTED_RESET, null, locale)));
                    }
                    if (isDummyMobile(user.getPrimaryMobile())) {
                        log.info("Blocked normal care app login for dummy-mobile employee {}", user.getUsername());
                        return ResponseEntity.ok().body(responseUtil.error(null, 1004,
                                "This employee does not have a registered mobile number. Please contact HR."));
                    }

                    Optional<Integer> passwordPolicyAttemptCount = getPasswordPolicyAttemptCount();
                    if (user.getPasswordExpiredDate().before(DateTimeUtil.getCurrentDateTime())) {
                        log.info("User password {} is expired", username);
                        updatePasswordExpireLogin(user);
                        return ResponseEntity.ok().body(responseUtil.error(null, 1003, messageSource.getMessage(ResponseMessageUtil.PASSWORD_EXPIRED_AT_LOGIN_TIME, null, locale)));
                    } else if (passwordPolicyAttemptCount.get() > 0 && user.getAttemptCount() > passwordPolicyAttemptCount.get()) {
                        log.info("User password {} is attempt exceed", user.getAttemptCount());
                        updatePasswordExpireLogin(user);
                        return ResponseEntity.ok().body(responseUtil.error(null, 1004, messageSource.getMessage(ResponseMessageUtil.PASSWORD_ATTEMPT_EXCEED, null, locale)));
                    }
                    ChannelRequestDTO channelRequestDTO = CommonRequestMapper.mapCommonRequest(loginRequestDTO, ChannelRequestDTO.class);
                    log.info("Before token request mapper {} ", channelRequestDTO);
                    ResponseEntity<ApiResponse<Object>> tokenResponse = tokenFeignClient.getToken(channelRequestDTO);
                    log.info("After token response {}", tokenResponse);
                    Object objectApiResponse = ExtractApiResponseUtil.extractApiResponse(tokenResponse);
                    log.info("After token mapper response {}", objectApiResponse);
                    updateSuccessLogin(user, loginRequestDTO);
                    log.info("After successful update application user");
                    AccessTokenResponseDTO accessTokenResponseDTO = gson.fromJson(gson.toJson(objectApiResponse), AccessTokenResponseDTO.class);
                    updateUserSession(user,accessTokenResponseDTO );
                    log.info("After successful update application user session");
                    ApplicationUserDetailsResponseDTO userProfileDetails = getUserProfileDetails(loginRequestDTO.getUsername(), loginRequestDTO);
                    userProfileDetails.setAccessToken(accessTokenResponseDTO.getAccessToken());
                    updateApplicationUserDetails(user);
                    return ResponseEntity.ok().body(responseUtil.success((Object) userProfileDetails, messageSource.getMessage(ResponseMessageUtil.AUTHENTICATION_SUCCESS, null, locale)));

                } else {
                    log.info("Processing login request password mismatch for username {} ", loginRequestDTO.getUsername());
                    updateWrongLogin(user);
                    return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(responseUtil.error(null, 1005, messageSource.getMessage(ResponseMessageUtil.USERNAME_PASSWORD_INVALID, null, locale)));
                }
            }).orElseGet(() -> {
                log.info("Processing login request user not found for username {} ", loginRequestDTO.getUsername());
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(responseUtil.error(null, 1006, messageSource.getMessage(ResponseMessageUtil.USERNAME_PASSWORD_INVALID, null, locale)));
            });

        } catch (Exception e) {
            log.error(e);
            throw e;
        }
    }

    private boolean isDummyMobile(String mobile) {
        return mobile != null && mobile.trim().startsWith(DUMMY_MOBILE_PREFIX);
    }

    private ResponseEntity<ApiResponse<Object>> loginWebUser(LoginRequestDTO loginRequestDTO, String username, String password, Locale locale) {
        Optional<WebUser> webUserOptional = webUserRepository.findByUsernameAndStatus(username, Status.ACTIVE);
        if (webUserOptional.isEmpty()) {
            webUserOptional = webUserRepository.findByEmailIgnoreCaseAndStatus(username, Status.ACTIVE);
        }

        return webUserOptional.map(webUser -> {
            if (!isHrAdmin(webUser)) {
                log.info("Web user {} is not allowed for assisted care app login", webUser.getUsername());
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(responseUtil.error(null, 1006,
                        messageSource.getMessage(ResponseMessageUtil.USERNAME_PASSWORD_INVALID, null, locale)));
            }

            String hashPasswordRequest;
            try {
                hashPasswordRequest = PasswordUtil.passwordEncoder(webUser.getUserKey(), password);
            } catch (NoSuchAlgorithmException e) {
                throw new RuntimeException(e);
            }

            if (!webUser.getPassword().equals(hashPasswordRequest)) {
                log.info("Processing assisted login password mismatch for username {} ", username);
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(responseUtil.error(null, 1005,
                        messageSource.getMessage(ResponseMessageUtil.USERNAME_PASSWORD_INVALID, null, locale)));
            }

            if (webUser.isReset() || webUser.getLoginStatus() == Status.INACTIVE) {
                log.info("Assisted login user is reset state or inactive {}", webUser.getUsername());
                return ResponseEntity.ok().body(responseUtil.error(null, 1004,
                        messageSource.getMessage(ResponseMessageUtil.LOGIN_STATUS_INACTIVE_OR_EXPECTED_RESET, null, locale)));
            }

            if (webUser.getPasswordExpiredDate().before(DateTimeUtil.getCurrentDateTime())) {
                log.info("Assisted login user password {} is expired", webUser.getUsername());
                return ResponseEntity.ok().body(responseUtil.error(null, 1003,
                        messageSource.getMessage(ResponseMessageUtil.PASSWORD_EXPIRED_AT_LOGIN_TIME, null, locale)));
            }

            ChannelRequestDTO channelRequestDTO = CommonRequestMapper.mapCommonRequest(loginRequestDTO, ChannelRequestDTO.class);
            channelRequestDTO.setUsername(WEB_TOKEN_USERNAME_PREFIX + webUser.getUsername());
            ResponseEntity<ApiResponse<Object>> tokenResponse = tokenFeignClient.getToken(channelRequestDTO);
            Object objectApiResponse = ExtractApiResponseUtil.extractApiResponse(tokenResponse);
            AccessTokenResponseDTO accessTokenResponseDTO = gson.fromJson(gson.toJson(objectApiResponse), AccessTokenResponseDTO.class);

            webUser.setLastLoggedDate(DateTimeUtil.getCurrentDateTime());
            webUser.setAttemptCount(0);
            webUserRepository.saveAndFlush(webUser);

            ApplicationUserDetailsResponseDTO response = new ApplicationUserDetailsResponseDTO();
            response.setAccessToken(accessTokenResponseDTO.getAccessToken());
            response.setUsername(webUser.getUsername());
            response.setPrimaryEmail(webUser.getEmail());
            response.setPrimaryMobile(webUser.getMobile());
            response.setLastLoggedDate(formatDateTime(webUser.getLastLoggedDate()));
            response.setLastPasswordChangeDate(formatDateTime(webUser.getLastPasswordChangeDate()));
            response.setPasswordExpiredDate(formatDateTime(webUser.getPasswordExpiredDate()));
            response.setUserType("HR_ADMIN");
            response.setAssistedClaim(true);
            if (webUser.getUserRole() != null) {
                response.setRoleCode(webUser.getUserRole().getCode());
                response.setRoleDescription(webUser.getUserRole().getDescription());
            }
            return ResponseEntity.ok().body(responseUtil.success((Object) response,
                    messageSource.getMessage(ResponseMessageUtil.AUTHENTICATION_SUCCESS, null, locale)));
        }).orElseGet(() -> {
            log.info("Processing login request user not found for username {} ", username);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(responseUtil.error(null, 1006,
                    messageSource.getMessage(ResponseMessageUtil.USERNAME_PASSWORD_INVALID, null, locale)));
        });
    }

    private boolean isHrAdmin(WebUser webUser) {
        return webUser != null
                && webUser.getLoginStatus() == Status.ACTIVE
                && webUser.getStatus() == Status.ACTIVE
                && webUser.getUserRole() != null
                && ASSISTED_LOGIN_ROLES.stream().anyMatch(role -> role.equalsIgnoreCase(webUser.getUserRole().getCode()));
    }

    private String formatDateTime(Date date) {
        return date == null ? null : DateTimeUtil.getYyyyMMddHHMmSsTimeFormatter(date);
    }
    @Transactional
    protected void updateApplicationUserDetails(ApplicationUser applicationUser) {
        try {
            log.info("User profile request update user details {} ", applicationUser);
            applicationUser.setExpectingFirstTimeLogging(false);
            applicationUserRepository.saveAndFlush(applicationUser);
        } catch (Exception e) {
            log.error(e);
            throw e;
        }
    }
    @Transactional
    protected ApplicationUserDetailsResponseDTO getUserProfileDetails(String username,LoginRequestDTO loginRequestDTO) {
        try {
           log.info("get user profile details by username login time{}", username);
            ChannelRequestDTO channelRequestDTO= CommonRequestMapper.mapCommonRequest(loginRequestDTO, ChannelRequestDTO.class);
            channelRequestDTO.setUsername(username);
            channelRequestDTO.setMessage(Messages.PROFILE_DETAILS.name());
            log.info("Before calling auth service {}", authFeignClient);
            ResponseEntity<ApiResponse<Object>> profileDetailsResponse = authFeignClient.getProfileDetails(channelRequestDTO);
            log.info("After response auth service {}", profileDetailsResponse);
            Object objectApiResponse = ExtractApiResponseUtil.extractApiResponse(profileDetailsResponse);
            log.info("After message mapper response {}", objectApiResponse);
            ApplicationUserDetailsResponseDTO applicationUserDetailsResponseDTO = modelMapper.map(objectApiResponse, ApplicationUserDetailsResponseDTO.class);
            if (applicationUserDetailsResponseDTO.getUserPersonalDetails() != null
                    && applicationUserDetailsResponseDTO.getUserPersonalDetails().getUserCompanyDetails() != null
                    && applicationUserDetailsResponseDTO.getUserPersonalDetails().getUserCompanyDetails().getPreviousPermanentDate() == null) {
                applicationUserDetailsResponseDTO.getUserPersonalDetails().getUserCompanyDetails()
                        .setPreviousPermanentDate(applicationUserDetailsResponseDTO.getUserPersonalDetails().getUserCompanyDetails().getPermanentDate());
                applicationUserDetailsResponseDTO.getUserPersonalDetails().getUserCompanyDetails().setPermanentDate(null);
            }
            log.info("Profile load status {}", applicationUserDetailsResponseDTO);
            return applicationUserDetailsResponseDTO;
        }catch (Exception e) {
            log.error(e);
            throw e;
        }
    }

    @Transactional
    protected ApplicationUserDeviceDetails updateUserDeviceDetails(ChannelMbDeviceDetailsDTO channelMbDeviceDetailsDTO) {
        try {
            log.info("Update use login device details ");
            ApplicationUserDeviceDetails applicationUserDeviceDetails = new ApplicationUserDeviceDetails();
            applicationUserDeviceDetails.setDeviceId(channelMbDeviceDetailsDTO.getDeviceId());
            applicationUserDeviceDetails.setDeviceModel(channelMbDeviceDetailsDTO.getDeviceModel());
            applicationUserDeviceDetails.setDeviceOS(channelMbDeviceDetailsDTO.getDeviceOS());
            applicationUserDeviceDetails.setDeviceName(channelMbDeviceDetailsDTO.getDeviceName());
            applicationUserDeviceDetails.setLongitude(channelMbDeviceDetailsDTO.getLongitude());
            applicationUserDeviceDetails.setLatitude(channelMbDeviceDetailsDTO.getLatitude());
            return applicationUserDeviceDetailsRepository.saveAndFlush(applicationUserDeviceDetails);
        } catch (Exception e) {
            log.error(e);
            throw e;
        }
    }

    @Transactional(readOnly = true)
    protected Optional<Integer> getPasswordPolicyAttemptCount() {
        try {
            log.info("Processing password policy attemptCount ");
            return applicationPasswordPolicyRepository.findPasswordPolicy().map(ApplicationPasswordPolicy::getAttemptExceedCount);
        } catch (Exception e) {
            log.error(e);
            throw e;
        }
    }

    @Transactional
    protected void updateSuccessLogin(ApplicationUser applicationUser, LoginRequestDTO loginRequestDTO) {
        try {
            log.info("Processing success login request username {}", loginRequestDTO.getUsername());
            applicationUser.setLoginStatus(Status.ACTIVE);
            applicationUser.setLastLoggedChannel(Channel.valueOf(loginRequestDTO.getChannel()));
            applicationUser.setLastLoggedDate(DateTimeUtil.getCurrentDateTime());
            if (loginRequestDTO.getChannel().equals(Channel.MB.name())) {
                applicationUser.setMbLastLoggedDate(DateTimeUtil.getCurrentDateTime());
                ApplicationUserDeviceDetails applicationUserDeviceDetails = updateUserDeviceDetails(loginRequestDTO.getDeviceDetails());
                applicationUser.setApplicationUserDeviceDetails(applicationUserDeviceDetails);
            } else {
                applicationUser.setOpLastLoggedDate(DateTimeUtil.getCurrentDateTime());
            }
            applicationUser.setPasswordExpiredDate(DateTimeUtil.get30FutureDate());
            applicationUser.setAttemptCount(0);
            applicationUserRepository.saveAndFlush(applicationUser);
            log.info("After success login request update data username {}", loginRequestDTO.getUsername());
        } catch (Exception e) {
            log.error(e);
            throw e;
        }
    }

    @Transactional
    protected void updateWrongLogin(ApplicationUser applicationUser) {
        try {
            log.info("Processing wrong login request  username {} attempt {} ",
                    applicationUser.getUsername(), applicationUser.getAttemptCount());
            Optional<Integer> attemptCount = getPasswordPolicyAttemptCount();
            if (attemptCount.get() > 0 && applicationUser.getAttemptCount() > attemptCount.get()) {
                log.info("Processing wrong login request username {} attempt {} login status {} ", applicationUser.getUsername()
                        , applicationUser.getAttemptCount(), applicationUser.getLoginStatus());
                applicationUser.setLoginStatus(Status.INACTIVE);
                applicationUser.setReset(true);
            }
            applicationUser.setAttemptCount(applicationUser.getAttemptCount() + 1);
            applicationUserRepository.saveAndFlush(applicationUser);
            log.info("After wrong login request update data username {}", applicationUser.getUsername());
        } catch (Exception e) {
            log.error(e);
            throw e;
        }
    }

    @Transactional
    protected void updatePasswordExpireLogin(ApplicationUser applicationUser) {
        try {
            log.info("Processing update password login request  username {} attempt {} ",
                    applicationUser.getUsername(), applicationUser.getAttemptCount());
            applicationUser.setLoginStatus(Status.INACTIVE);
            applicationUser.setReset(true);
            applicationUserRepository.saveAndFlush(applicationUser);
            log.info("After update password login request update data username {}", applicationUser.getUsername());
        } catch (Exception e) {
            log.error(e);
            throw e;
        }
    }

    @Transactional
    protected void updateUserSession(ApplicationUser applicationUser, AccessTokenResponseDTO accessTokenResponseDTO) {
        try {
            log.info("Processing update user session request username {} ", applicationUser.getUsername());
            applicationUserSessionRepository.deleteAllByApplicationUser(applicationUser);
            log.info("After user session all deleted {} ", applicationUser.getUsername());
            ApplicationUserSession applicationUserSession = new ApplicationUserSession();
            applicationUserSession.setStatus(Status.ACTIVE);
            applicationUserSession.setApplicationUser(applicationUser);
            applicationUserSession.setToken(accessTokenResponseDTO.getAccessToken());
            applicationUserSessionRepository.saveAndFlush(applicationUserSession);
            log.info("After update user session update data username {}", applicationUser.getUsername());
        } catch (Exception e) {
            log.error(e);
            throw e;
        }
    }

    @Override
    @Transactional
    public ResponseEntity<ApiResponse<Object>> logOut(ChannelRequestDTO channelRequestDTO, Locale locale) {
        try {
            log.info("User logout action {} ", channelRequestDTO.getUsername());

            ApplicationUser applicationUser = applicationUserRepository.
                    findByUsername(channelRequestDTO.getUsername().trim()).orElse(null);

            if(applicationUser != null) {
                log.info("Inside logout user {} ",applicationUser.getUsername());
                ApplicationUserSession applicationUserSession = applicationUserSessionRepository.
                        findByApplicationUserAndStatus(applicationUser,Status.ACTIVE).orElse(null);
                if(applicationUserSession != null) {
                    log.info("Found token session inactive {}", applicationUserSession.getId());
                    applicationUserSession.setStatus(Status.INACTIVE);
                }
            }
            return ResponseEntity.ok().body(responseUtil.success(null, messageSource.getMessage(ResponseMessageUtil.LOGOUT_SUCCESS, null, locale)));
        }catch (Exception e) {
            log.error(e);
            throw e;
        }
    }
}
