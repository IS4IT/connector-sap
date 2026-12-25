*** Settings ***
Documentation     HR data for the live tests of role assignments: creates what is missing.
...
...               Existing objects are left as they are. To start over, run delete.robot first.
...
...               | position 40900001 | held by user ZZTEST_HR directly |
...               | position 40900002 | in org unit 40900003, held by person 90000001, who is user ZZTEST_HR_P |
...               | person 90000002 | has no position and no user |
Resource          /opt/testkit/resources/testkit.resource
Suite Setup       Connect Sap From Config
Suite Teardown    Close Sap Connection


*** Variables ***
${OM_BEGIN}        2020-01-01
${HR_BEGIN}        2026-01-01
${COMPOSITE}       SAP_BC_TWB_TESTER
${SINGLE}          SAP_IDOC_EVERYONE


*** Test Cases ***
Users
    Create User If Missing    ZZTEST_HR    Connector Test HR
    Create User If Missing    ZZTEST_HR_P    Connector Test HR Person

Position Held By A User
    ${exists}=    Om Object Exists    S    40900001
    IF    not ${exists}
        Create Position    ZZ connector test position 1    object_id=40900001    valid_from=${OM_BEGIN}
        ...    roles=${COMPOSITE},${SINGLE}
        Link Om Objects    S    40900001    A008    US    ZZTEST_HR    valid_from=${HR_BEGIN}    percentage=100
    END

Org Unit With A Position
    ${exists}=    Om Object Exists    O    40900003
    IF    not ${exists}
        Create Org Unit    ZZ connector test org unit    object_id=40900003    valid_from=${OM_BEGIN}
    END
    ${exists}=    Om Object Exists    S    40900002
    IF    not ${exists}
        Create Position    ZZ connector test position 2    object_id=40900002    valid_from=${OM_BEGIN}
        ...    org_unit=40900003    roles=${SINGLE}
    END

Persons
    ${exists}=    Person Exists    90000001
    IF    not ${exists}
        Hire Person    Paula    ZZTest-Position    personnel_number=90000001    valid_from=${HR_BEGIN}
        ...    position=40900002    sap_user=ZZTEST_HR_P    email=PAULA@EXAMPLE.COM
    END
    ${exists}=    Person Exists    90000002
    IF    not ${exists}
        Hire Person    Otto    ZZTest-Ohneposition    personnel_number=90000002    valid_from=${HR_BEGIN}
        ...    email=OTTO@EXAMPLE.COM
    END

Users Get The Roles Of Their Positions
    Run User Comparison    ${COMPOSITE}    ${SINGLE}
    User Should Have Role    ZZTEST_HR    ${COMPOSITE}    origin=hr
    User Should Have Role    ZZTEST_HR    ${SINGLE}    origin=hr
    User Should Have Role    ZZTEST_HR    SAP_BC_STWB_WORK_ALL    origin=composite
    User Should Have Role    ZZTEST_HR_P    ${SINGLE}    origin=hr


*** Keywords ***
Create User If Missing
    [Arguments]    ${name}    ${last_name}
    ${exists}=    Sap User Exists    ${name}
    IF    not ${exists}    Create Sap User    ${name}    ${last_name}
