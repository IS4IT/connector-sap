*** Settings ***
Documentation     Deletes the HR data that create.robot creates.
Resource          /opt/testkit/resources/testkit.resource
Suite Setup       Connect Sap From Config
Suite Teardown    Close Sap Connection


*** Test Cases ***
Persons
    FOR    ${number}    IN    90000001    90000002
        ${exists}=    Person Exists    ${number}
        IF    ${exists}    Delete Person    ${number}
    END

Organisation
    FOR    ${type}    ${id}    IN    S    40900001    S    40900002    O    40900003
        ${exists}=    Om Object Exists    ${type}    ${id}
        IF    ${exists}    Delete Om Object    ${type}    ${id}
    END

Users
    FOR    ${name}    IN    ZZTEST_HR    ZZTEST_HR_P
        ${exists}=    Sap User Exists    ${name}
        IF    ${exists}    Delete Sap User    ${name}
    END
