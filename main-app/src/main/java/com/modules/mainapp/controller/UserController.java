package com.modules.mainapp.controller;

import com.modules.authmodule.model.User;
import com.modules.authmodule.request.*;
import com.modules.authmodule.service.AuthService;
import com.modules.authmodule.service.ConfirmationEmailService;
import com.modules.authmodule.service.UserService;
import com.modules.common.responses.AuthResponse;
import com.modules.common.responses.DataResponse;
import com.modules.mainapp.security.CredentialEndpointGuard;
import com.modules.servletconfiguration.security.JwtService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@CrossOrigin(origins = "*", maxAge = 3600)
@RestController
@RequestMapping("/api")
public class UserController {
    @Autowired
    private UserService userService;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private AuthService authService;
    @Autowired
    private CredentialEndpointGuard credentialGuard;
    @Autowired
    private ConfirmationEmailService confirmationEmails;


    @GetMapping("/user/check")
    public ResponseEntity<?> checkUser(@RequestHeader("Authorization") String authorizationHeader) {
        try {
            // Verifica che l'intestazione Authorization sia presente e valida
            if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
                return ResponseEntity.status(401).body("Missing or invalid Authorization header");
            }
            String token = authorizationHeader.substring(7);
            AuthResponse response = authService.checkToken(token);
            if(response == null)
                throw new Exception("Unauthorized");
            return ResponseEntity.ok(response);

        } catch (Exception e) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
    }

    @GetMapping("/getAgencyName/{id}")
    public ResponseEntity<DataResponse<String>> getAgencyName(@PathVariable("id") long id){
        String value = userService.getAgencyNameById(id);
        return ResponseEntity.status(value == null ? 400 : 200).body(new DataResponse<>(value));
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginUser loginUser, HttpServletRequest request) {
        // reCAPTCHA v3 + limiti sui tentativi falliti (vedi CredentialEndpointGuard): l'app nativa entra senza token
        CredentialEndpointGuard.Decision guard =
                credentialGuard.checkLogin(request, loginUser.getEmailUsername(), loginUser.getRecaptchaToken());
        if (!guard.allowed()) return ResponseEntity.status(guard.status()).body(guard.body());

        DataResponse<AuthResponse> dataResponse = authService.login(loginUser.getEmailUsername(), loginUser.getPassword());
        AuthResponse auth = dataResponse.getData();
        if (auth != null) {
            if (auth.getStatus() == 401) credentialGuard.loginFailed(request, loginUser.getEmailUsername());
            else credentialGuard.loginSucceeded(loginUser.getEmailUsername());
        }
        return ResponseEntity.status(dataResponse.getData() == null ? 400 : 200).body(dataResponse.getData());
    }

    @PostMapping("/signupAgency")
    public ResponseEntity<?> signupAgency(
            @ModelAttribute SignupAgency signupAgency,
            @RequestParam(required = false) MultipartFile file,
            @RequestParam(value = "recaptchaToken", required = false) String recaptchaToken,
            HttpServletRequest request
    ) {
        CredentialEndpointGuard.Decision guard =
                credentialGuard.checkSignup(request, recaptchaToken, CredentialEndpointGuard.ACTION_SIGNUP);
        if (!guard.allowed()) return ResponseEntity.status(guard.status()).body(guard.body());
        try {
            return registered(authService.signupAgency(signupAgency, file));
        } catch (ResponseStatusException e) {
            return refused(e);
        }
    }

    @PostMapping("/signupWaiter")
    public ResponseEntity<?> signupAgency(@RequestBody SignupWaiter signupWaiter, HttpServletRequest request) {
        CredentialEndpointGuard.Decision guard = credentialGuard.checkSignup(
                request, signupWaiter.getRecaptchaToken(), CredentialEndpointGuard.ACTION_SIGNUP_STAFF);
        if (!guard.allowed()) return ResponseEntity.status(guard.status()).body(guard.body());
        try {
            return registered(authService.signupWaiter(signupWaiter));
        } catch (ResponseStatusException e) {
            return refused(e);
        }
    }

    /**
     * Account creato: 200 con {@code true} come sempre, oppure {@code {"emailSent": false}} se l'email di conferma non è
     * partita (l'account è valido: accedendo si può chiedere un nuovo link). Dati non validi: 400 con {@code false}.
     */
    private ResponseEntity<?> registered(User user) {
        if (user == null) return ResponseEntity.status(400).body(false);
        if (confirmationEmails.send(user)) return ResponseEntity.ok(true);
        return ResponseEntity.ok(Map.of("emailSent", false));
    }

    /** Rifiuto con un motivo che chi si registra può capire: {message}, mostrato dal sito. */
    private static ResponseEntity<?> refused(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", String.valueOf(e.getReason())));
    }

    @PreAuthorize("hasAnyRole('ROLE_ADMIN', 'ROLE_WAITER', 'ROLE_DELIVERY')")
    @PostMapping("/users/updateData")
    public ResponseEntity<?> updateUserData(@RequestBody UpdateData updateData) {
        if (!updateData.validate()) {
            return ResponseEntity.status(400).body("Payload error");
        }

        DataResponse<Boolean> dataResponse = userService.updateProfile(updateData);
        return ResponseEntity.status(dataResponse.getData() ? 200 : 400).body(dataResponse.getData());
    }

    @PreAuthorize("hasAnyRole('ROLE_ADMIN', 'ROLE_WAITER', 'ROLE_DELIVERY')")
    @PostMapping("/users/changePassword")
    public ResponseEntity<?> updateUserData(@RequestBody ChangePassword changePassword) {
        if (!changePassword.validate()) {
            return ResponseEntity.status(400).body("Payload error");
        }
        DataResponse<Boolean> dataResponse = userService.changePassword(changePassword);
        return ResponseEntity.status(dataResponse.getData() ? 200 : 400).body(dataResponse.getData());
    }

    //@PreAuthorize("hasAnyRole('ROLE_ADMIN', 'ROLE_WAITER')")
    @GetMapping("/users/confirmEmail/{code}")
    public ResponseEntity<?> confirmEmail(@PathVariable("code") String code){
        return ResponseEntity.ok(authService.confirmEmailOtpCodeLink(code));
    }

    //@PreAuthorize("hasAnyRole('ROLE_ADMIN', 'ROLE_WAITER')")
    @GetMapping("/users/confirmPhone/{code}")
    public ResponseEntity<?> confirmPhone(@PathVariable("code") String code){
        return ResponseEntity.ok(authService.confirmPhoneOtpCodeLink(code));
    }

    @PreAuthorize("hasAnyRole('ROLE_ADMIN', 'ROLE_WAITER', 'ROLE_DELIVERY')")
    @GetMapping("/users/confirmGeneral/{code}")
    public ResponseEntity<?> confirmGeneral(@PathVariable("code") String code){
        return ResponseEntity.ok(authService.confirmGeneralOtpCodeLink(code));
    }

    @PreAuthorize("hasAnyRole('ROLE_ADMIN')")
    @GetMapping("/users/confirmWaiterAdmin/{id}")
    public ResponseEntity<?> confirmWaiterAdmin(@PathVariable("id") long id){
        // Solo camerieri/rider del proprio locale: altrimenti 404 (non riveliamo utenti di altri locali)
        try {
            return ResponseEntity.ok(authService.confirmWaiterAdminRegistration(id));
        } catch (java.util.NoSuchElementException e) {
            return ResponseEntity.status(404).body(false);
        }
    }

    @PreAuthorize("hasAnyRole('ROLE_ADMIN')")
    @GetMapping("/users/getInviteUrlWaiter")
    public ResponseEntity<?> getInviteUrlWaiter(){
        return ResponseEntity.ok(new DataResponse<>(authService.getUrlInvite(false)));
    }

    @PreAuthorize("hasAnyRole('ROLE_ADMIN')")
    @GetMapping("/users/getInviteUrlAdmin")
    public ResponseEntity<?> getInviteUrlAdmin(){
        return ResponseEntity.ok(new DataResponse<>(authService.getUrlInvite(true)));
    }

    @PreAuthorize("hasAnyRole('ROLE_ADMIN')")
    @GetMapping("/users/getWaiters")
    public ResponseEntity<?> getWaiters(){
        return ResponseEntity.ok(new DataResponse<>(userService.getAllWaiters()));
    }

    @PreAuthorize("hasAnyRole('ROLE_ADMIN')")
    @GetMapping("/users/getAdmins")
    public ResponseEntity<?> getAdmins(){
        return ResponseEntity.ok(new DataResponse<>(userService.getAllAdmins()));
    }

    @PreAuthorize("hasAnyRole('ROLE_ADMIN')")
    @GetMapping("/users/deleteWaiter/{id}")
    public ResponseEntity<?> deleteWaiter(@PathVariable("id") long id){
        try {
            return ResponseEntity.ok(new DataResponse<>(userService.deleteWaiter(id)));
        } catch (java.util.NoSuchElementException e) {
            return ResponseEntity.status(404).body(new DataResponse<>(false));
        }
    }

    @GetMapping("/users/resendEmailVerification/{id}/{code}")
    public ResponseEntity<?> resendEmailVerification(@PathVariable("id") long id, @PathVariable("code") String code){
        try {
            return ResponseEntity.ok(new DataResponse<>(userService.resendEmailVerification(id, code)));
        } catch (ResponseStatusException e) {
            return refused(e);
        }
    }

//@GetMapping("/public/testemail")
//public ResponseEntity<?> testemail(){
//    userService.sendOtpToEmail(4);
//    return ResponseEntity.status(404).body("work in progress");
//}

}
