<?php
$hostname = getenv('MAIL_HOSTNAME');
if (!$hostname || !filter_var($hostname, FILTER_VALIDATE_DOMAIN, FILTER_FLAG_HOSTNAME)) {
    throw new RuntimeException('MAIL_HOSTNAME must be a valid DNS hostname');
}
$config['smtp_user'] = '%u';
$config['smtp_pass'] = '%p';
$config['imap_conn_options'] = [
    'ssl' => ['verify_peer' => true, 'verify_peer_name' => true, 'peer_name' => $hostname],
];
// MAIL_TLS_CA_FILE: the operator's own CA, which webmail then trusts alone. Empty, as
// init-secrets.sh creates it, trusts the public CAs the image carries.
$ca = '/run/secrets/mail_tls_ca';
if (filesize($ca) > 0) {
    if (!is_readable($ca) || !str_contains(file_get_contents($ca), '-----BEGIN CERTIFICATE-----')) {
        throw new RuntimeException('MAIL_TLS_CA_FILE must hold PEM certificates that every user can read');
    }
    $config['imap_conn_options']['ssl']['cafile'] = $ca;
}
$config['smtp_conn_options'] = $config['imap_conn_options'];
// Reached only through the operator's HTTPS proxy, which Roundcube does not see as HTTPS.
$config['use_https'] = true;
$desKey = rtrim(file_get_contents('/run/secrets/roundcube_des_key'), "\r\n");
if (strlen($desKey) !== 24) {
    throw new RuntimeException('Roundcube encryption key must contain exactly 24 characters');
}
$config['des_key'] = $desKey;
