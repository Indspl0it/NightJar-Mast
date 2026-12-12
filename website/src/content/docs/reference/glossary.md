---
title: Glossary
description: The cellular and modem terms that NightJar Mast and this site use, each with its full name, one plain meaning and its public specification.
---

## App terms

| Term | Meaning |
|---|---|
| Alert | A record that NightJar opens from a medium or strong signal. |
| Area learning | The period in which NightJar learns the usual radio conditions of an area. An area is learned after three different days. |
| Info row | A Timeline row for a weak signal alone. Info rows fold by day, and NightJar keeps their detail for 7 days. |
| Mark | A choice on the Tower screen: trusted or untrusted. NightJar marks a tower untrusted from Threat evidence. |
| Tower | The radio site that the phone connects to. The app and this site say "tower" where the 3GPP specifications say "cell". The terms Cell ID and Physical Cell Identity (PCI) keep the 3GPP name. |
| Tower state | The one state of a tower: Known, New, Suspect or Untrusted. |
| Verdict | The result word of NightJar: Secure, Info, Suspicious or Threat. |

## Cellular and modem terms

The specification links go to the public 3GPP archive. Each folder there holds all versions of one specification.

| Term | Meaning | Specification |
|---|---|---|
| A5 | A5 ciphers for 2G. The family of 2G ciphers. A5/0 is no encryption, researchers can break A5/1 and A5/2, and A5/3 is stronger. | [TS 43.020](https://www.3gpp.org/ftp/Specs/archive/43_series/43.020/) |
| AKA | Authentication and Key Agreement. The procedure in which the SIM and the network prove their identity to each other and make new keys. | [TS 33.401](https://www.3gpp.org/ftp/Specs/archive/33_series/33.401/) |
| ARFCN | Absolute Radio Frequency Channel Number. The number of the radio channel that a tower uses, which shows the frequency band. | [TS 45.005 (2G)](https://www.3gpp.org/ftp/Specs/archive/45_series/45.005/), [TS 36.101 (LTE)](https://www.3gpp.org/ftp/Specs/archive/36_series/36.101/) |
| BSIC | Base Station Identity Code. A short code that a 2G tower sends, so the phone can tell near towers apart. | [TS 23.003](https://www.3gpp.org/ftp/Specs/archive/23_series/23.003/) |
| DIAG | Qualcomm diagnostic interface. The modem port for logs and test commands that the root bridge reads. |  |
| ECI | E-UTRAN Cell Identity. The 28-bit global ID of an LTE tower inside its network. | [TS 36.331](https://www.3gpp.org/ftp/Specs/archive/36_series/36.331/) |
| EEA0 | EPS Encryption Algorithm 0. Null encryption on the 4G or 5G radio link. A person with radio equipment can read the data. | [TS 33.401](https://www.3gpp.org/ftp/Specs/archive/33_series/33.401/) |
| EEA1 | EPS Encryption Algorithm 1 (SNOW 3G). Encryption of the 4G or 5G radio link with the SNOW 3G cipher. | [TS 33.401](https://www.3gpp.org/ftp/Specs/archive/33_series/33.401/) |
| EEA2 | EPS Encryption Algorithm 2 (AES). Encryption of the 4G or 5G radio link with the AES cipher. | [TS 33.401](https://www.3gpp.org/ftp/Specs/archive/33_series/33.401/) |
| EEA3 | EPS Encryption Algorithm 3 (ZUC). Encryption of the 4G or 5G radio link with the ZUC cipher. | [TS 33.401](https://www.3gpp.org/ftp/Specs/archive/33_series/33.401/) |
| eNodeB | Evolved Node B. The LTE base station. Its ID is the upper 20 bits of the ECI of each of its towers. |  |
| eSIM | Embedded SIM. A SIM chip in the phone (eUICC) that holds profiles that you download instead of a plastic card. |  |
| GEA0, UEA0 | Null encryption for 2G packet data (GEA0) and for 3G (UEA0). | [TS 43.020](https://www.3gpp.org/ftp/Specs/archive/43_series/43.020/), [TS 33.102](https://www.3gpp.org/ftp/Specs/archive/33_series/33.102/) |
| Geohash | A short text code for a rectangle on the map. Six characters cover about 1.2 km by 0.6 km. |  |
| GNSS | Global Navigation Satellite System. The satellite positioning systems, such as GPS and Galileo. |  |
| IKE | Internet Key Exchange. The key exchange that sets up the encrypted tunnel for Wi-Fi calling. | [RFC 7296](https://www.rfc-editor.org/rfc/rfc7296) |
| IMEI | International Mobile Equipment Identity. The permanent number of your phone hardware. A fake tower can ask for it to track the phone. | [TS 23.003](https://www.3gpp.org/ftp/Specs/archive/23_series/23.003/) |
| IMEISV | IMEI and Software Version. The IMEI with the software version number of the phone. | [TS 23.003](https://www.3gpp.org/ftp/Specs/archive/23_series/23.003/) |
| IMSI | International Mobile Subscriber Identity. The permanent number of your SIM. A fake tower can ask for it to track the phone. | [TS 23.003](https://www.3gpp.org/ftp/Specs/archive/23_series/23.003/) |
| LAC | Location Area Code. The code of a group of 2G and 3G towers. Your phone tells the network when this code changes. | [TS 23.003](https://www.3gpp.org/ftp/Specs/archive/23_series/23.003/) |
| LPP | LTE Positioning Protocol. The protocol that the network uses to ask an LTE phone for positioning data. | [TS 36.355](https://www.3gpp.org/ftp/Specs/archive/36_series/36.355/) |
| MCC | Mobile Country Code. A code of three digits that identifies the country of a mobile network. | [TS 23.003](https://www.3gpp.org/ftp/Specs/archive/23_series/23.003/) |
| MDT | Minimization of Drive Tests. Measurements that the phone logs and reports to the network, sometimes with its location. | [TS 37.320](https://www.3gpp.org/ftp/Specs/archive/37_series/37.320/) |
| MNC | Mobile Network Code. A code of two or three digits that identifies the carrier in a country. | [TS 23.003](https://www.3gpp.org/ftp/Specs/archive/23_series/23.003/) |
| NAS | Non-Access Stratum. The messages between your phone and the core network for registration, identity and security. | [TS 24.301 (LTE)](https://www.3gpp.org/ftp/Specs/archive/24_series/24.301/), [TS 24.501 (5G)](https://www.3gpp.org/ftp/Specs/archive/24_series/24.501/) |
| NCI | NR Cell Identity. The 36-bit global ID of a 5G NR tower inside its network. | [TS 38.331](https://www.3gpp.org/ftp/Specs/archive/38_series/38.331/) |
| NEA0, EIA0, NIA0 | Null encryption on 5G (NEA0), and null integrity protection on 4G (EIA0) and 5G (NIA0). | [TS 33.401](https://www.3gpp.org/ftp/Specs/archive/33_series/33.401/), [TS 33.501](https://www.3gpp.org/ftp/Specs/archive/33_series/33.501/) |
| NITZ | Network Identity and Time Zone. A message in which the network sends its name, the time and the time zone to the phone. | [TS 22.042](https://www.3gpp.org/ftp/Specs/archive/22_series/22.042/) |
| NR | New Radio. The 5G radio technology. SA (standalone) uses a 5G core, and NSA (non-standalone) uses an LTE core. | [TS 38.331](https://www.3gpp.org/ftp/Specs/archive/38_series/38.331/) |
| OMA DM | OMA Device Management. A protocol that lets a carrier change phone settings remotely. |  |
| PCI | Physical Cell Identity. A short number that a 4G or 5G tower sends. Near towers use different numbers, and far towers can use the same number. | [TS 36.211](https://www.3gpp.org/ftp/Specs/archive/36_series/36.211/) |
| PLMN | Public Land Mobile Network. One mobile network, identified by its MCC and MNC together. | [TS 23.003](https://www.3gpp.org/ftp/Specs/archive/23_series/23.003/) |
| QMI | Qualcomm MSM Interface. The message protocol of the services on a Qualcomm modem. |  |
| QRTR | Qualcomm IPC Router. The socket family that carries QMI messages between Android and the modem. |  |
| RCS | Rich Communication Services. Carrier messaging over IP, set up by a provisioning exchange with the carrier. |  |
| RLF | Radio Link Failure. A radio connection that drops because the phone can't hear the tower or the tower can't hear the phone. | [TS 36.331](https://www.3gpp.org/ftp/Specs/archive/36_series/36.331/) |
| RRC | Radio Resource Control. The protocol that starts and stops the radio link between the phone and the tower. | [TS 36.331 (LTE)](https://www.3gpp.org/ftp/Specs/archive/36_series/36.331/), [TS 38.331 (5G NR)](https://www.3gpp.org/ftp/Specs/archive/38_series/38.331/) |
| RRLP | Radio Resource LCS Protocol. The 2G protocol that the network uses to ask for the phone position. | [TS 44.031](https://www.3gpp.org/ftp/Specs/archive/44_series/44.031/) |
| RSRP | Reference Signal Received Power. The signal level of an LTE or 5G tower at the phone, in dBm. | [TS 36.214](https://www.3gpp.org/ftp/Specs/archive/36_series/36.214/) |
| SC=0 | Start encryption: no. The 2G tower told the phone to use no encryption, so a person with radio equipment can hear calls and read SMS. | [TS 44.018](https://www.3gpp.org/ftp/Specs/archive/44_series/44.018/) |
| Security Mode Command | The NAS or RRC message that starts encryption and integrity protection with the chosen algorithms. | [TS 24.301](https://www.3gpp.org/ftp/Specs/archive/24_series/24.301/), [TS 36.331](https://www.3gpp.org/ftp/Specs/archive/36_series/36.331/) |
| SIB | System Information Block. A block of setup data that a cell broadcasts to each phone in range. | [TS 36.331](https://www.3gpp.org/ftp/Specs/archive/36_series/36.331/) |
| SINR | Signal to Interference plus Noise Ratio. The signal level against interference and noise, in dB. A low value at a strong signal is a sign of interference. | [TS 36.214](https://www.3gpp.org/ftp/Specs/archive/36_series/36.214/) |
| SQN | Sequence Number. The counter that the SIM and the network use in AKA to reject old authentication data. | [TS 33.102](https://www.3gpp.org/ftp/Specs/archive/33_series/33.102/) |
| SUCI | Subscription Concealed Identifier. The encrypted form of your SIM identity on 5G. With the null scheme, the SIM sends the identity in clear. NightJar reads the SIM settings and shows the result as **Identity sent in clear**. | [TS 33.501](https://www.3gpp.org/ftp/Specs/archive/33_series/33.501/) |
| SUPL | Secure User Plane Location. An OMA protocol that carries positioning data over the data connection. |  |
| TA | Timing Advance. A value that shows the approximate distance between the phone and the tower. | [TS 36.213](https://www.3gpp.org/ftp/Specs/archive/36_series/36.213/) |
| TAC | Tracking Area Code. The code of a group of 4G and 5G towers. Your phone tells the network when this code changes. | [TS 23.003](https://www.3gpp.org/ftp/Specs/archive/23_series/23.003/) |
