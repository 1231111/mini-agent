package com.miniagent.config.cloud;
import com.miniagent.config.entity.User;
import com.miniagent.config.repository.UserRepository;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class CloudAccountIdentityTest {
    @Test void mapsLocalUserToExternalAccountId(){
        var users=mock(UserRepository.class);User row=new User();row.setId(4L);row.setExternalId("9001");row.setCloudAgentToken("atk_device");
        when(users.findById(4L)).thenReturn(Optional.of(row));
        var identity=new CloudAccountIdentity(users,false).resolve(4L);
        assertThat(identity.accountUserId()).isEqualTo(9001);assertThat(identity.agentToken()).isEqualTo("atk_device");
    }
    @Test void invalidMappingNeverFallsBackToLocalPrimaryKey(){
        var users=mock(UserRepository.class);User row=new User();row.setId(4L);
        when(users.findById(4L)).thenReturn(Optional.of(row));
        assertThatThrownBy(()->new CloudAccountIdentity(users,false).resolve(4L)).isInstanceOf(CloudAccountException.class);
    }
    @Test void sharedDatabaseUsesValidatedLocalIdentity(){
        var users=mock(UserRepository.class);User row=new User();row.setId(4L);
        when(users.findById(4L)).thenReturn(Optional.of(row));
        assertThat(new CloudAccountIdentity(users,true).resolve(4L).accountUserId()).isEqualTo(4);
    }
}
